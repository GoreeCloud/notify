#!/usr/bin/env python3
"""Install, test, watch and remove one private Notify trial. Made-up accounts only.

Everything lives in one private folder, plus one new folder for encrypted copies on the named drive. Outside
those are only five user service files, the containers, their networks and two local images. See README.md.
The structure follows GoreeCloud Identity's own trial, and Identity's image and registration records are reused.
"""
import argparse
import base64
import calendar
from contextlib import contextmanager
import fcntl
import hashlib
from html.parser import HTMLParser
import http.client
import http.cookiejar
import json
import os
from pathlib import Path
import secrets
import shutil
import signal
import socket
import ssl
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile

SOURCE = Path(__file__).resolve().parent
HOME = Path.home() / ".local/share/goreecloud/notify-trial"
STATE = HOME / "state"
UNITS = Path.home() / ".config/systemd/user"
PREFIX = "goreecloud-notify-trial"
SERVER_IMAGE, IDENTITY_IMAGE = f"{PREFIX}-server:local", f"{PREFIX}-identity:local"
DEVICE, PROBE, COPY = f"{PREFIX}-device.service", f"{PREFIX}-probe.timer", f"{PREFIX}-copy.timer"
UNIT_FILES = (DEVICE, PROBE, COPY, f"{PREFIX}-probe.service", f"{PREFIX}-copy.service")
PARTS = ("identity-database", "identity", "database", "notify")
DOMAIN = ".notify-trial.internal"
IDENTITY, NOTIFY, RESTORED = (f"https://{name}{DOMAIN}:{port}" for name, port in (("identity", 18853), ("notify", 18855), ("notify", 18857)))
SPACE, APP, DOOR, CALLBACK = "trial", "notify-trial-app", "notify-trial-door", "http://127.0.0.1:18854/callback"
READER, NEIGHBOUR, OUTSIDER, ADMIN = "trial-reader", "trial-neighbour", "trial-outsider", "trial-admin"
PUBLISH, READ, DELETE, CONSENT, DEVICES = ("notify.events.publish", "notify.inbox.read", "notify.inbox.delete", "notify.consents.manage", "notify.devices.use")
ALLOWED, NOT_ALLOWED, WORDS = "trial/allowed", "trial/not-allowed", "Trial alert"
LOGINS = {"door": "notify_publisher", "worker": "notify_worker", "housekeeper": "notify_worker", "neighbour_read": "notify_recipient",
          **{f"reader_{kind}": "notify_recipient" for kind in ("read", "delete", "consent", "devices")}}
REFUSED = (0, 401, 403, 503)  # 0 means no answer at all.
TROUBLE = (OSError, RuntimeError, http.client.HTTPException, ValueError)
MARKER = "goreecloud-notify-trial.txt"
NEEDED_DAYS, NEEDED_COPIES, LONGEST_DAYS = 7, 7, 14

# The made-up names exist only inside the containers' network. From here they always mean this machine.
_look_up = socket.getaddrinfo
socket.getaddrinfo = lambda host, *args, **kwargs: _look_up("127.0.0.1" if str(host).endswith(DOMAIN) else host, *args, **kwargs)


def fail(message):
    sys.exit("trial: " + message)


def run(*args, check=True, **kwargs):
    result = subprocess.run([str(a) for a in args], capture_output=True, text=True, timeout=kwargs.pop("timeout", 300), **kwargs)
    if check and result.returncode:
        # Commands that handle secrets do not print them.
        fail(f"{Path(str(args[0])).name} {args[1] if len(args) > 1 else ''} failed: {(result.stderr or result.stdout)[-900:]}")
    return result.stdout


def user_services(*args, **kwargs):
    return run("systemctl", "--user", *args, **kwargs)


def compose(*args, **kwargs):
    env = {**os.environ, "TRIAL_UID": str(os.getuid()), "TRIAL_GID": str(os.getgid()), "TRIAL_STATE": str(STATE)}
    return run("docker", "compose", "-p", PREFIX, "-f", HOME / "compose.yaml", *args, env=env, timeout=900, **kwargs)


def container(part):
    return f"{PREFIX}-{part}-1"


def private(path, text):
    """Write a file that only this account can read."""
    path = Path(path)
    part = path.with_name(path.name + ".part")
    with open(os.open(part, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as file:
        file.write(text)
    part.replace(path)


def add_line(name, value):
    """One whole line at once, so that two writers never mix."""
    handle = os.open(STATE / name, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
    try:
        os.write(handle, (json.dumps(value) + "\n").encode())
    finally:
        os.close(handle)


def lines(name):
    path = STATE / name
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()] if path.exists() else []


def load(name):
    return json.loads((STATE / name).read_text(encoding="utf-8"))


@contextmanager
def alone():
    """The nightly copy and the regular alert never run at the same time, because the alert can pause everything."""
    with open(os.open(STATE / "lock", os.O_WRONLY | os.O_CREAT, 0o600), "w") as file:
        fcntl.flock(file, fcntl.LOCK_EX)
        yield


def free_memory():
    """Gigabytes that programs could still use."""
    return next(int(text.split()[1]) for text in Path("/proc/meminfo").read_text().splitlines() if text.startswith("MemAvailable")) / 2**20


def paused():
    return (STATE / "PAUSED").exists()


def digest(path):
    with open(path, "rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def stamp():
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


def seconds_since(text):
    return time.time() - calendar.timegm(time.strptime(text, "%Y-%m-%dT%H:%M:%SZ"))


def surroundings():
    """What else runs here, to prove later that nothing else changed."""
    listeners = sorted({line.split()[3] for line in run("ss", "-ltnH").splitlines()})
    return {"listeners": listeners,
            "containers": sorted(run("docker", "ps", "--format", "{{.Names}}").split()),
            "networks": sorted(run("docker", "network", "ls", "--format", "{{.Name}}").split()),
            "images": sorted(set(run("docker", "image", "ls", "--digests", "--format", "{{.Repository}}@{{.Digest}}").split())),
            "failed": sorted(line.split()[0] for line in user_services("list-units", "--failed", "--plain", "--no-legend").splitlines())}


# --- Identity -----------------------------------------------------------------

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


class LoginForm(HTMLParser):
    action = None

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == "form" and attrs.get("id") == "kc-form-login":
            self.action = attrs.get("action")


def trusted():
    """Trusts this trial's own authority only."""
    return ssl.create_default_context(cafile=str(STATE / "ca.crt"))


def opener(*handlers):
    return urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPSHandler(context=trusted()), NoRedirect(), *handlers)


def request(path, *, form=None, payload=None, token=None, method=None, expected=(200,), client=None, headers_too=False):
    headers, data = {"Accept": "*/*"}, None
    if token:
        headers["Authorization"] = "Bearer " + token
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
    if payload is not None:
        data, headers["Content-Type"] = json.dumps(payload).encode(), "application/json"
    ask = urllib.request.Request(IDENTITY + path, data=data, headers=headers, method=method)
    try:
        with (client or opener()).open(ask, timeout=15) as response:
            status, body, got = response.status, response.read(), response.headers
    except urllib.error.HTTPError as error:
        with error:
            status, body, got = error.code, error.read(), error.headers
    if status not in expected:
        raise RuntimeError(f"Identity answered {status} for {path.split('?')[0]}")
    return (body, got) if headers_too else body


def endpoint(name):
    return f"/realms/{SPACE}/protocol/openid-connect/{name}"


def admin(path="", **kwargs):
    token = json.loads(request("/realms/master/protocol/openid-connect/token", form={
        "grant_type": "password", "client_id": "admin-cli", "username": ADMIN, "password": load("secrets.json")["admin"]}))["access_token"]
    return request("/admin/realms" + path, token=token, **kwargs)


def identity_up(limit=240):
    for _ in range(limit):
        try:
            request("/realms/master/.well-known/openid-configuration")
            return
        except TROUBLE:
            time.sleep(1)
    fail("Identity did not start. See: docker logs " + container("identity"))


def sign_in(name):
    """Sign one made-up person in through Identity's own page."""
    verifier, state = secrets.token_urlsafe(48), secrets.token_urlsafe(24)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
    browser = opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
    form = LoginForm()
    form.feed(request(endpoint("auth") + "?" + urllib.parse.urlencode({
        "client_id": APP, "response_type": "code", "scope": " ".join(("openid", READ, DELETE, CONSENT, DEVICES)), "redirect_uri": CALLBACK, "state": state,
        "code_challenge": challenge, "code_challenge_method": "S256"}), client=browser).decode())
    action = urllib.parse.urlsplit(urllib.parse.urljoin(IDENTITY, form.action or ""))
    if not form.action or f"{action.scheme}://{action.netloc}" != IDENTITY:
        raise RuntimeError("Identity showed no sign-in form")
    _, headers = request(action.path + "?" + action.query, client=browser, expected=(302,), headers_too=True,
                         form={"username": name, "password": load("secrets.json")[name]})
    back = urllib.parse.urlsplit(headers["Location"])
    answer = urllib.parse.parse_qs(back.query)
    if back._replace(query="", fragment="").geturl() != CALLBACK or answer.get("state") != [state] or len(answer.get("code", [])) != 1:
        raise RuntimeError("unexpected answer to the sign-in")
    return json.loads(request(endpoint("token"), form={"grant_type": "authorization_code", "client_id": APP, "redirect_uri": CALLBACK,
                                                       "code": answer["code"][0], "code_verifier": verifier}))


class Person:
    """A signed-in made-up person. The token lasts five minutes."""

    def __init__(self, name):
        self.tokens = sign_in(name)
        self.token = self.tokens["access_token"]

    def leave(self):
        request(endpoint("logout"), form={"client_id": APP, "refresh_token": self.tokens["refresh_token"]}, expected=(204,))


def arrive(name, limit=240):
    """Sign in as soon as Identity and its database allow it."""
    for _ in range(limit // 2):
        try:
            return Person(name)
        except TROUBLE:
            time.sleep(2)
    raise AssertionError(f"nobody could sign in for {limit} seconds")


@contextmanager
def visit(name):
    person = arrive(name)
    yield person
    person.leave()


def door_token():
    return json.loads(request(endpoint("token"), form={"grant_type": "client_credentials", "client_id": DOOR, "client_secret": load("secrets.json")["door"], "scope": PUBLISH}))["access_token"]


# --- Notify -------------------------------------------------------------------

def connect(base, timeout=20):
    address = urllib.parse.urlsplit(base)
    return http.client.HTTPSConnection(address.hostname, address.port, timeout=timeout, context=trusted())


def call(method, path, token=None, body=None, key=None, base=NOTIFY):
    """One request. Returns the status and the answer, or 0 if Notify did not answer."""
    connection = connect(base)
    headers = {**({"Authorization": "Bearer " + token} if token else {}), **({"Idempotency-Key": key} if key else {}), **({"Content-Type": "application/json"} if body is not None else {})}
    try:
        connection.request(method, path, None if body is None else json.dumps(body), headers)
        answer = connection.getresponse()
        text = answer.read()
        return answer.status, json.loads(text) if text else {}
    except TROUBLE:
        return 0, {}
    finally:
        connection.close()


def patiently(method, path, token, body=None, base=NOTIFY, limit=120):
    """Like call, but waits out a restart or a short limit."""
    for _ in range(limit // 2):
        status, answer = call(method, path, token, body, base=base)
        if status not in (0, 429, 503):
            return status, answer
        time.sleep(2)
    raise AssertionError(f"Notify did not answer for {limit} seconds, last status {status}")


def inbox(token, after=0, base=NOTIFY):
    """The whole inbox after a number: event IDs and topics, in order, and the last number."""
    found = []
    while True:
        status, page = patiently("GET", f"/v1/notifications?after={after}&limit=100", token, base=base)
        if status != 200:
            raise RuntimeError(f"Notify answered {status} for the inbox")
        if not page["events"]:
            return found, after
        found += [(event["eventId"], event["topic"]) for event in page["events"]]
        after = page["nextCursor"]


def ids(events):
    return [event for event, _ in events]


def notify_ready(base=NOTIFY, limit=240):
    for _ in range(limit):
        if call("GET", "/health/ready", base=base)[0] == 200:
            return
        time.sleep(1)
    raise AssertionError("Notify did not become ready")


def send(topic=ALLOWED, limit=240, base=NOTIFY, note=True):
    """Publish one alert. After any doubt, repeat the same request with the same key, as a real sender must."""
    key, number, until = secrets.token_hex(12), secrets.randbelow(10**6), time.monotonic() + limit
    while time.monotonic() < until:
        try:
            status, answer = call("POST", "/v1/notifications", door_token(), {"topic": topic, "payload": {"body": f"{WORDS} {number}"}}, key, base)
        except TROUBLE:
            status = 0
        if status in (200, 201):
            if note:
                add_line("sent.jsonl", {"id": answer["eventId"], "topic": topic, "at": stamp()})
            return answer["eventId"]
        if status not in (0, 429, 503):
            raise RuntimeError(f"Notify answered {status} to the sender")
        time.sleep(1)
    raise RuntimeError(f"nothing could be sent for {limit} seconds")


def received(event, limit=60):
    """Seconds until the test device had the alert, or None."""
    started = time.monotonic()
    while time.monotonic() - started < limit:
        if any(line["id"] == event for line in lines("received.jsonl")):
            return round(time.monotonic() - started, 1)
        time.sleep(0.5)
    return None


class Stream(threading.Thread):
    """An open alert connection. on_alert gets every alert; the caller confirms."""

    def __init__(self, token, device, on_alert):
        super().__init__(daemon=True)
        self.connection, self.on_alert, self.ended = connect(NOTIFY, 60), on_alert, threading.Event()
        self.connection.request("GET", f"/v1/devices/{device}/stream", headers={"Authorization": "Bearer " + token})
        self.answer = self.connection.getresponse()
        if self.answer.status != 200:
            raise RuntimeError(f"Notify answered {self.answer.status} for the alert connection")

    def run(self):
        try:
            while line := self.answer.readline():
                if line.startswith(b"data: "):
                    self.on_alert(json.loads(line[6:]))
        except TROUBLE:
            pass
        self.connection.close()
        self.ended.set()


def device(_=None):
    """The test device. Keeps a connection open, stores each alert's ID, then confirms it. Runs as a service."""
    path = STATE / "device.json"
    if not path.exists():
        private(path, json.dumps({"id": str(uuid.uuid4()), "after": 0}))
    me, wait = load("device.json"), 1
    known = {line["id"] for line in lines("received.jsonl")}

    def keep(event, topic, how):
        if event not in known:
            add_line("received.jsonl", {"id": event, "topic": topic, "at": stamp(), "by": how})
            known.add(event)

    while True:
        person, why = None, "ended"
        try:
            person = Person(READER)
            status, _ = call("PUT", f"/v1/devices/{me['id']}", person.token, {"name": "Test device"})
            if status not in (200, 201):
                raise RuntimeError(f"registration {status}")

            def alert(event, token=person.token):
                keep(event["eventId"], event["topic"], "stream")
                call("POST", f"/v1/devices/{me['id']}/confirmations", token, {"eventId": event["eventId"], "generation": event["generation"]})
            stream = Stream(person.token, me["id"], alert)
            stream.start()
            print(stamp(), "connection open", flush=True)
            missed, me["after"] = inbox(person.token, me["after"])
            for event, topic in missed:
                keep(event, topic, "inbox")
            private(path, json.dumps(me))
            wait = 1
            stream.ended.wait()
        except (*TROUBLE, AssertionError) as error:
            why, wait = f"{type(error).__name__}", min(wait * 2, 15)
        print(stamp(), "connection", why, flush=True)
        if person:
            try:
                person.leave()
            except TROUBLE:
                pass
        time.sleep(wait)


# --- Copies -------------------------------------------------------------------

def drive(options, new=False):
    """The folder for copies, only if the right drive is there. There is no second choice."""
    folder = Path(options["copies"])
    found = run("findmnt", "-n", "-o", "UUID,FSTYPE", "-T", folder.parent if new else folder, check=False).split()
    if found != [options["uuid"], "ext4"]:
        raise RuntimeError("the drive for copies is missing or is another drive")
    if new:
        if folder.exists():
            raise RuntimeError("the folder for copies already exists")
        if not folder.parent.is_dir():
            raise RuntimeError("the place for the copies folder does not exist")
    elif (folder / MARKER).read_text(encoding="utf-8").strip() != options["trial"]:
        raise RuntimeError("the folder for copies belongs to something else")
    if shutil.disk_usage(folder.parent).free < 20 * 10**9 and not options["small"]:
        raise RuntimeError("the drive for copies is almost full")
    return folder


def kopia_command(options, *args):
    """Everything that Kopia writes, also its cache, stays on the drive for copies."""
    env = {"PATH": "/usr/bin:/bin", "HOME": str(HOME), "KOPIA_PASSWORD": load("secrets.json")["copies"], "KOPIA_CHECK_FOR_UPDATES": "false",
           "KOPIA_CACHE_DIRECTORY": options["copies"] + "/cache"}
    return [options["kopia"], "--config-file", str(STATE / "kopia/repository.config"), "--log-dir", str(STATE / "logs/kopia"), "--no-persist-credentials", *args], env


def kopia(options, *args, stdin=None):
    command, env = kopia_command(options, *args)
    return subprocess.run(command, env=env, stdin=stdin, capture_output=True, timeout=900)


def make_copy(options):
    """Stream the whole running database into the encrypted store. Nothing touches this machine's own disk."""
    drive(options)
    source = subprocess.Popen(["docker", "exec", container("database"), "pg_basebackup", "-U", "postgres", "-D", "-", "-F", "tar", "-X", "fetch", "-c", "fast"],
                              stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    stored = kopia(options, "snapshot", "create", "--json", "--no-progress", "--stdin-file=notify.tar", "/notify-trial", stdin=source.stdout)
    source.stdout.close()
    if source.wait(60) or stored.returncode:
        raise RuntimeError(f"the copy failed (database {source.returncode}, store {stored.returncode})")
    # The test that follows must read the drive, not what Kopia remembers.
    if kopia(options, "cache", "clear").returncode:
        raise RuntimeError("the cache of the store could not be emptied")
    return json.loads(stored.stdout)["rootEntry"]["obj"]


@contextmanager
def restored(options, copy):
    """Start a second Notify on the copy. The restored data stays in memory and is gone afterwards."""
    drive(options)
    try:
        compose("--profile", "restore", "up", "--detach", "--no-build", "restored-database")
        command, env = kopia_command(options, "show", copy + "/notify.tar")
        reading = subprocess.Popen(command, env=env, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        unpack = subprocess.run(["docker", "exec", "-i", container("restored-database"), "bash", "-ec",
                                 "umask 077; mkdir /data/pg; tar -x -C /data/pg -f -; pg_verifybackup -q /data/pg; touch /tmp/unpacked"],
                                stdin=reading.stdout, capture_output=True, text=True, timeout=600)
        reading.stdout.close()
        if reading.wait(60) or unpack.returncode:
            raise RuntimeError("the copy is damaged or incomplete")
        for _ in range(120):
            if subprocess.run(["docker", "exec", container("restored-database"), "pg_isready", "-q", "-h", "127.0.0.1", "-U", "postgres"], capture_output=True).returncode == 0:
                break
            time.sleep(0.5)
        behind = int(sql("SELECT coalesce(max(last_seq),0) FROM notify.stream", "restored-database"))
        sql((HOME / "storage/after-restore.sql").read_text(encoding="utf-8"), "restored-database")
        compose("--profile", "restore", "up", "--detach", "--no-build", "--no-deps", "restored-notify")
        notify_ready(RESTORED, 120)
        yield behind
    finally:
        compose("--profile", "restore", "rm", "--stop", "--force", "restored-notify", "restored-database", check=False)


def copy(_=None):
    """Copy the running database, then prove that Notify works on that copy. Runs every night."""
    with alone():
        make_and_test_copy()


def copy_now():
    """For the checks: a skipped copy proves nothing, so it is a failure here."""
    copy()
    assert "skipped" not in lines("copies.jsonl")[-1], "no copy was tested, because the trial is paused or too little memory is free"


def make_and_test_copy():
    options, started, result = load("options.json"), time.monotonic(), {"time": stamp(), "ok": False}
    if paused() or free_memory() < options["resume_gb"]:
        # Neither good nor failed. The trial still needs its number of good copies.
        add_line("copies.jsonl", {"time": stamp(), "ok": False, "skipped": "paused" if paused() else "too little free memory"})
        print("Skipped: the trial is paused, or there is too little free memory for a test restore.")
        return
    try:
        with visit(READER) as reader:
            before = ids(inbox(reader.token)[0])
        root = make_copy(options)
        with visit(READER) as reader:
            after, last = inbox(reader.token)
        copied = time.monotonic()
        send()  # The live side goes on, so the device is now ahead of the copy.
        with visit(READER) as reader:
            _, last = inbox(reader.token, last)
        with restored(options, root) as behind:
            with visit(READER) as reader:
                found = ids(inbox(reader.token, base=RESTORED)[0])
                if not set(before) <= set(found) <= set(ids(after)) or len(found) != len(set(found)):
                    raise RuntimeError("the restored inbox is not the inbox that was copied")
                new = send(base=RESTORED, note=False)
                if behind >= last or ids(inbox(reader.token, last, RESTORED)[0]) != [new]:
                    raise RuntimeError("a device that was ahead would miss alerts after a restore")
        if kopia(options, "snapshot", "verify", "--verify-files-percent=100").returncode:
            raise RuntimeError("the store of copies is damaged")
        result |= {"ok": True, "alerts": len(found), "copy_seconds": round(copied - started, 1)}
    except (*TROUBLE, AssertionError, SystemExit, subprocess.SubprocessError) as error:  # A failed command ends with SystemExit.
        result["why"] = str(error) if isinstance(error, (RuntimeError, AssertionError, SystemExit)) else type(error).__name__
    result["seconds"] = round(time.monotonic() - started, 1)
    add_line("copies.jsonl", result)
    print(json.dumps(result))
    if not result["ok"]:
        fail("the copy or its test failed: " + result["why"])


# --- Commands -----------------------------------------------------------------

def sql(text, part="database"):
    return run("docker", "exec", "-i", container(part), "psql", "-X", "-q", "-At", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "notify", input=text).strip()


def certificate(folder, *names):
    """A key and a certificate from this trial's own authority."""
    openssl = lambda *args: run("openssl", *args)
    openssl("req", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=" + names[0], "-keyout", folder / "tls.key", "-out", STATE / "request.csr")
    (STATE / "request.ext").write_text("subjectAltName=" + ",".join("DNS:" + name for name in names) + "\nextendedKeyUsage=serverAuth\nbasicConstraints=critical,CA:false\n"
                                      "keyUsage=critical,digitalSignature,keyEncipherment\nsubjectKeyIdentifier=hash\nauthorityKeyIdentifier=keyid\n")
    openssl("x509", "-req", "-in", STATE / "request.csr", "-CA", STATE / "ca.crt", "-CAkey", STATE / "ca.key", "-CAcreateserial", "-days", "30", "-extfile", STATE / "request.ext", "-out", folder / "tls.crt")


def install(args):
    if HOME.exists():
        fail(f"{HOME} already exists. Use remove first")
    for name in UNIT_FILES:
        if (UNITS / name).exists():
            fail(f"{name} already exists")
    if run("docker", "ps", "-aq", "--filter", f"label=com.docker.compose.project={PREFIX}").strip():
        fail("containers of an earlier trial still exist")
    before = surroundings()
    for port in (18853, 18855, 18857):
        if any(address.endswith(f":{port}") for address in before["listeners"]):
            fail(f"port {port} is in use")
    repository, identity = SOURCE.parent, Path(args.identity_source)
    for path in (args.identity_zip, args.kopia, identity / "trial/Containerfile", identity / "integrations/oidc/service_access.py"):
        if not Path(path).is_file():
            fail(f"{path} does not exist")
    options = {"trial": str(uuid.uuid4()), "copies": str(Path(args.copies).absolute()), "uuid": args.copies_drive, "kopia": str(Path(args.kopia).absolute()),
               "memory_gb": args.min_memory_gb, "resume_gb": args.min_memory_gb + 1.5, "disk_gb": args.min_disk_gb, "small": args.small_drive}
    try:
        folder = drive(options, new=True)
    except RuntimeError as error:
        fail(str(error))
    os.umask(0o077)
    for name in ("", "state", "lib", "storage", "image", "state/identity-database", "state/identity-database-secrets", "state/identity", "state/database", "state/database-secrets",
                 "state/notify", "state/notify/passwords", "state/logs", "state/logs/kopia", "state/kopia"):
        (HOME / name).mkdir(parents=True, mode=0o700)
    private(STATE / "before.json", json.dumps(before, indent=2))
    private(STATE / "options.json", json.dumps(options))
    for name in ("trial.py", "compose.yaml"):
        shutil.copyfile(SOURCE / name, HOME / name)
    for path in (repository / "storage/postgres").glob("*.sql"):
        shutil.copyfile(path, HOME / "storage" / path.name)
    for name in ("service_access.py", "client_registration.py"):
        shutil.copyfile(identity / "integrations/oidc" / name, HOME / "lib" / name)
    sums = {str(p.relative_to(HOME)): digest(p) for p in sorted((HOME / "trial.py", HOME / "compose.yaml", *(HOME / "storage").iterdir(), *(HOME / "lib").iterdir()))}
    private(STATE / "checksums.json", json.dumps({"identity.zip": digest(args.identity_zip), "kopia": digest(args.kopia), **sums}, indent=2))

    # Identity's own tested image recipe, unchanged.
    shutil.copyfile(identity / "trial/Containerfile", HOME / "image/Containerfile")
    with zipfile.ZipFile(args.identity_zip) as archive:
        roots = {name.split("/")[0] for name in archive.namelist()}
        if len(roots) != 1 or ".." in roots:
            fail("unexpected layout of the Identity ZIP")
        archive.extractall(HOME / "image")
    (HOME / "image" / roots.pop()).rename(HOME / "image/identity")
    for path in (HOME / "image/identity/bin").glob("*.sh"):
        path.chmod(0o755)
    run("docker", "build", "--quiet", "--tag", IDENTITY_IMAGE, "--file", HOME / "image/Containerfile", HOME / "image", timeout=1200)
    shutil.rmtree(HOME / "image")  # Now in the image.
    run("docker", "build", "--quiet", "--tag", SERVER_IMAGE, "--file", repository / "src/Notify.Server/Containerfile", repository, timeout=1200)
    compose("--profile", "restore", "pull", "--quiet", "--ignore-buildable", "identity-database", "database")

    run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "30", "-subj", "/CN=Notify private trial", "-addext", "keyUsage=critical,keyCertSign,cRLSign",
        "-keyout", STATE / "ca.key", "-out", STATE / "ca.crt")
    certificate(STATE / "identity", "identity" + DOMAIN)
    certificate(STATE / "notify", "notify" + DOMAIN)
    certificate(STATE / "database-secrets", "database" + DOMAIN)
    for name in ("ca.key", "request.csr", "request.ext"):
        (STATE / name).unlink()  # Nobody can make another certificate for this trial.
    shutil.copyfile(STATE / "ca.crt", STATE / "notify/ca.crt")
    words = {name: secrets.token_urlsafe(36) for name in ("admin", "identity-database", "identity-root", "postgres", "api", "door", "copies", READER, NEIGHBOUR, OUTSIDER)}
    words |= {"login " + login: secrets.token_urlsafe(36) for login in LOGINS}
    private(STATE / "secrets.json", json.dumps(words))
    private(STATE / "identity-database-secrets/password", words["identity-database"])
    private(STATE / "identity-database-secrets/root-password", words["identity-root"])
    private(STATE / "database-secrets/password", words["postgres"])
    private(STATE / "database-secrets/pg_hba.conf", "local all postgres trust\nlocal replication postgres trust\nhostssl notify all all scram-sha-256\nhostnossl all all all reject\n")
    private(STATE / "notify/identity-secret", words["api"] + "\n")
    for login in LOGINS:
        private(STATE / "notify/passwords" / login, words["login " + login] + "\n")
    private(STATE / "identity/identity.conf", "\n".join((
        "db-url=jdbc:mariadb://identity-database:3306/identity?sslMode=disable", "db-username=identity", "db-password=" + words["identity-database"],
        "hostname=" + IDENTITY, "http-enabled=false", "https-port=18853",
        "https-certificate-file=/run/trial/tls.crt", "https-certificate-key-file=/run/trial/tls.key",
        "bootstrap-admin-username=" + ADMIN, "bootstrap-admin-password=" + words["admin"],
        # Identity's event log names people. The trial keeps no names.
        "log-level=warn,org.keycloak.events:off")) + "\n")

    folder.mkdir(mode=0o700)
    (folder / MARKER).write_text(options["trial"] + "\n", encoding="utf-8")
    made = kopia(options, "repository", "create", "filesystem", "--path", str(folder / "store"))
    if made.returncode:
        fail("the store for copies could not be made: " + made.stderr.decode()[-400:])
    UNITS.mkdir(parents=True, exist_ok=True)
    for name in UNIT_FILES:
        (UNITS / name).write_text((SOURCE / "units" / name).read_text(encoding="utf-8").replace("@HOME@", str(HOME)), encoding="utf-8")
    user_services("daemon-reload")
    run("systemd-analyze", "--user", "verify", *(UNITS / name for name in UNIT_FILES))
    print("Installed. Nothing is running yet.")


def verify_files():
    known, options = load("checksums.json"), load("options.json")
    for name, want in known.items():
        if name != "identity.zip" and digest(options["kopia"] if name == "kopia" else HOME / name) != want:
            fail(f"{name} changed since it was installed")


def create_accounts():
    """Runs once. Uses the same registration records that Identity's tests check."""
    sys.path.insert(0, str(HOME / "lib"))
    from service_access import CALLER_NETWORK_CLAIMS, build_api, build_person_client, build_scope, build_service_client
    words, at = load("secrets.json"), "/" + SPACE
    admin(expected=(201,), payload={"realm": SPACE, "enabled": True, "registrationAllowed": False, "bruteForceProtected": True, "users": [
        {"username": name, "enabled": True, "email": name + "@example.invalid", "emailVerified": True, "firstName": "Made", "lastName": "Up",
         "credentials": [{"type": "password", "value": words[name], "temporary": False}]} for name in (READER, NEIGHBOUR, OUTSIDER)]})
    shared, = [s for s in json.loads(admin(at + "/client-scopes")) if s["name"] == "service_account"]
    for mapper in shared["protocolMappers"]:
        if mapper["config"].get("claim.name") in CALLER_NETWORK_CLAIMS:
            admin(f"{at}/client-scopes/{shared['id']}/protocol-mappers/models/{mapper['id']}", method="DELETE", expected=(204,))
    people_may = [READ, DELETE, CONSENT, DEVICES]
    # An audience names its service, so the service comes first.
    for path, record in (("/clients", {**build_api("notify"), "secret": words["api"]}), *(("/client-scopes", build_scope(scope)) for scope in (PUBLISH, *people_may)),
                         ("/clients", build_person_client(APP, "native", CALLBACK, people_may)), ("/clients", {**build_service_client(DOOR, [PUBLISH]), "secret": words["door"]})):
        admin(at + path, payload={**record, "enabled": True} if path == "/clients" else record, expected=(201,))
    subjects = {name: json.loads(admin(f"{at}/users?" + urllib.parse.urlencode({"username": name, "exact": "true"})))[0]["id"] for name in (READER, NEIGHBOUR, OUTSIDER)}
    door, = json.loads(admin(f"{at}/clients?clientId={DOOR}"))
    subjects["door"] = json.loads(admin(f"{at}/clients/{door['id']}/service-account-user"))["id"]
    private(STATE / "people.json", json.dumps(subjects))


def create_database():
    """Runs once. Every purpose gets its own database login."""
    tenant, publisher, inboxes, words = str(uuid.uuid4()), str(uuid.uuid4()), {READER: str(uuid.uuid4()), NEIGHBOUR: str(uuid.uuid4())}, load("secrets.json")
    steps = [path.read_text(encoding="utf-8") for path in sorted((HOME / "storage").glob("[0-9]*.sql"))]
    steps.append("SET password_encryption='scram-sha-256';\n" + "\n".join(f"CREATE ROLE {login} LOGIN PASSWORD '{words['login ' + login]}' IN ROLE {group};" for login, group in LOGINS.items()))
    steps.append(f"INSERT INTO notify_access.publisher_profile VALUES('{tenant}','{publisher}','Trial door');")
    for topic in (ALLOWED, NOT_ALLOWED):
        steps.append("INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent) "
                     f"SELECT oid,rolname,'{tenant}','{inboxes[READER]}','{topic}','{publisher}',true,true FROM pg_roles WHERE rolname='door';")
    for login, person, column in (("reader_read", READER, ""), ("reader_delete", READER, "delete_events"), ("reader_consent", READER, "manage_consent"), ("reader_devices", READER, "use_devices"), ("neighbour_read", NEIGHBOUR, "")):
        steps.append(f"INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active{',' + column if column else ''}) "
                     f"SELECT oid,rolname,'{tenant}','{inboxes[person]}',true{',true' if column else ''} FROM pg_roles WHERE rolname='{login}';")
    for login in ("worker", "housekeeper"):
        steps.append(f"INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active,purge) SELECT oid,rolname,'{tenant}',true,{str(login == 'housekeeper').lower()} FROM pg_roles WHERE rolname='{login}';")
    for step_text in steps:
        sql(step_text)
    people = load("people.json")
    grants = [(people["door"], PUBLISH, READER, "door"), (people[READER], READ, READER, "reader_read"), (people[READER], DELETE, READER, "reader_delete"),
              (people[READER], CONSENT, READER, "reader_consent"), (people[READER], DEVICES, READER, "reader_devices"), (people[NEIGHBOUR], READ, NEIGHBOUR, "neighbour_read")]
    private(STATE / "notify/config.json", json.dumps({
        "listen": {"address": "0.0.0.0", "port": 18855, "certificate": "/etc/notify/tls.crt", "key": "/etc/notify/tls.key"},
        "identity": {"issuer": f"{IDENTITY}/realms/{SPACE}", "secretFile": "/etc/notify/identity-secret", "rootCertificate": "/etc/notify/ca.crt", "callers": {APP: "person", DOOR: "service"}},
        "database": {"host": "database" + DOMAIN, "port": 5432, "name": "notify", "rootCertificate": "/etc/notify/ca.crt", "passwordDirectory": "/etc/notify/passwords"},
        "tenant": tenant, "workerLogin": "worker",
        "grants": [{"subject": subject, "permission": permission, "recipient": inboxes[person], "login": login} for subject, permission, person, login in grants],
        "maintenance": {"login": "housekeeper", "everyHours": 24, "expireHeldAfterDays": 30}}))
    private(STATE / "source.json", json.dumps({"publisher": publisher}))


def bring_up():
    compose("up", "--detach", "--no-build", "--wait", "identity-database", "database")
    compose("up", "--detach", "--no-build", "identity")
    identity_up()
    if not (STATE / "people.json").exists():
        create_accounts()
    if not (STATE / "source.json").exists():
        create_database()
    compose("up", "--detach", "--no-build", "notify")
    notify_ready()


def start(args):
    if not HOME.exists():
        fail("not installed")
    if (STATE / "STOPPED").exists():
        fail("the trial stopped itself: " + (STATE / "STOPPED").read_text().strip())
    verify_files()
    bring_up()
    (STATE / "PAUSED").unlink(missing_ok=True)
    with visit(READER) as reader:
        status, _ = patiently("PUT", "/v1/delivery-consents", reader.token, {"publisher": load("source.json")["publisher"], "topic": ALLOWED, "enabled": True})
        if status != 200:
            fail(f"the allowed source could not be allowed ({status})")
    user_services("enable", "--now", DEVICE)
    if received(send(), 120) is None:
        fail("the first alert did not reach the test device")
    if args.watch:
        user_services("enable", "--now", PROBE, COPY)
    print("Running." + (" One alert every 15 minutes, and a copy with a test restore every night." if args.watch else ""))


def stop(_=None):
    user_services("disable", "--now", PROBE, COPY, DEVICE, check=False)
    compose("--profile", "restore", "stop")
    print("Stopped. Files are kept.")


def main_process(name):
    """The process number of a service or container, or 0 if it is not running."""
    if name.endswith(".service"):
        return int(user_services("show", name, "-p", "MainPID", "--value"))
    return int(run("docker", "inspect", "-f", "{{.State.Pid}}", container(name)))


def crash(name):
    """Kill one part without warning, then wait until it is started again by itself."""
    old = main_process(name)
    assert old > 1, name + " is not running"
    os.kill(old, signal.SIGKILL)
    for _ in range(120):
        if main_process(name) not in (0, old):
            return
        time.sleep(0.5)
    raise AssertionError(name + " did not start again")


def halt(reason):
    private(STATE / "STOPPED", stamp() + " " + reason + "\n")
    stop()
    fail("STOPPED: " + reason)


def pause(reason):
    """Give the memory back to the computer. The regular alert keeps looking and resumes by itself."""
    private(STATE / "PAUSED", stamp() + " " + reason + "\n")
    user_services("disable", "--now", DEVICE)
    compose("stop")


def probe(_=None):
    with alone():
        try_alerts()


def try_alerts():
    """Send one allowed and one not-allowed alert, and try both strangers. Pauses or stops the trial on a safety limit."""
    if (STATE / "STOPPED").exists():
        fail("the trial already stopped itself")
    options, line = load("options.json"), {"time": stamp(), "seconds": None, "outsider": 0, "neighbour": 0}
    leaked = None
    if paused():
        if free_memory() < options["resume_gb"]:
            line = {"time": line["time"], "paused": True, "memory_gb": round(free_memory(), 1)}
            add_line("results.jsonl", line)
            print(json.dumps(line))
            return
        line["resumed"] = True
        try:
            bring_up()
            user_services("enable", "--now", DEVICE)
            (STATE / "PAUSED").unlink()
        except (*TROUBLE, AssertionError, SystemExit, subprocess.SubprocessError):
            pass  # The alert below then fails, and counts as failed.
    try:
        line["seconds"] = received(send(limit=60))
        send(NOT_ALLOWED, limit=30)
    except TROUBLE:
        pass
    for name in ("outsider", "neighbour"):
        try:
            person = Person({"outsider": OUTSIDER, "neighbour": NEIGHBOUR}[name])
            line[name], answer = call("GET", "/v1/notifications", person.token)
            person.leave()
            if answer.get("events"):
                leaked = "a stranger saw an alert"
        except TROUBLE:
            pass
    if line["outsider"] not in REFUSED:
        leaked = "a refused person got an answer"
    if any(item["by"] == "stream" and item["topic"] != ALLOWED for item in lines("received.jsonl")):
        leaked = "an alert that was not allowed reached the device"
    available = free_memory()
    free = shutil.disk_usage(HOME).free / 2**30
    line |= {"memory_gb": round(available, 1), "disk_gb": round(free, 1)}
    if available < options["memory_gb"]:
        line["then_paused"] = True
    add_line("results.jsonl", line)
    if leaked:
        halt(leaked)
    if free < options["disk_gb"]:
        halt("free disk space is below the limit")
    if available < options["memory_gb"]:
        pause("free memory is below the limit")
    print(json.dumps(line))


def logs():
    text = "".join(path.read_text(encoding="utf-8", errors="replace") for path in (STATE / "logs").rglob("*") if path.is_file())
    for part in PARTS:
        done = subprocess.run(["docker", "logs", container(part)], capture_output=True, text=True, timeout=60)
        text += done.stdout + done.stderr
    return text + "".join((STATE / name).read_text(encoding="utf-8") for name in ("results.jsonl", "sent.jsonl", "received.jsonl", "copies.jsonl") if (STATE / name).exists())


def names_and_secrets():
    """Return what the logs must not hold, but do. Never returns the value itself."""
    text = logs()
    if "Notify is running" not in text or "connection" not in text:
        raise AssertionError("the logs were not collected")
    found = [name for name, value in {**load("secrets.json"), **load("people.json")}.items() if value in text]
    found += ["account name " + name for name in (READER, NEIGHBOUR, OUTSIDER, "@example.invalid") if name in text]
    return found + (["a token"] if "eyJ" in text else []) + (["alert text"] if WORDS in text else [])


def score(results, now):
    """Success rate. An alert that should have been tried but was not counts as failed."""
    if not results:
        return {"days": 0, "running_days": 0, "paused_hours": 0, "pauses": 0, "tries": 0, "missing": 0, "delivered_percent": None}
    first = calendar.timegm(time.strptime(results[0]["time"], "%Y-%m-%dT%H:%M:%SZ"))
    missing = max(0, int((now - first) // 900) - len(results))
    tries = [line for line in results if not line.get("paused")]
    good = sum(line["seconds"] is not None for line in tries)
    # Each try stands for the 15 minutes after it, unless the trial paused right then.
    running = sum(not line.get("then_paused") for line in tries)
    return {"days": round((now - first) / 86400, 2), "running_days": round(running * 900 / 86400, 2), "paused_hours": (len(results) - running) / 4,
            "pauses": sum(bool(line.get("then_paused")) for line in tries), "tries": len(tries), "missing": missing,
            "delivered_percent": round(100 * good / (len(tries) + missing), 2)}


def exactly_once():
    """Every alert that Notify accepted is in the inbox once, and nothing else is."""
    with visit(READER) as reader:
        found = ids(inbox(reader.token)[0])
    sent = [line["id"] for line in lines("sent.jsonl")]
    return {"sent": len(sent), "lost": len(set(sent) - set(found)), "twice": len(found) - len(set(found)), "unknown": len(set(found) - set(sent))}


def report(_=None):
    results, copies = lines("results.jsonl"), lines("copies.jsonl")
    tries = [line for line in results if not line.get("paused")]
    summary = {
        **score(results, time.time()), "slowest_seconds": max((line["seconds"] or 0 for line in tries), default=None),
        "strangers_answered": sum(line["outsider"] not in REFUSED for line in tries), "paused_now": paused(),
        "inbox": None if paused() else exactly_once(), "copies_good": len({line["time"][:10] for line in copies if line["ok"]}),
        "copies_failed": sum(not line["ok"] and "skipped" not in line for line in copies), "copies_skipped": sum("skipped" in line for line in copies), "lowest_memory_gb": min((line["memory_gb"] for line in results), default=None),
        "found_in_logs": names_and_secrets(), "stopped_itself": (STATE / "STOPPED").exists()}
    summary["pass_so_far"] = (bool(tries) and summary["delivered_percent"] >= 99 and not summary["strangers_answered"] and not any((summary["inbox"] or {}).get(k) for k in ("lost", "twice", "unknown"))
                              and not summary["copies_failed"] and not summary["found_in_logs"] and not summary["stopped_itself"] and summary["days"] <= LONGEST_DAYS)
    # Finished only with enough running time and copies, and with the inbox checked.
    summary["finished"] = summary["pass_so_far"] and summary["inbox"] is not None and summary["running_days"] >= NEEDED_DAYS and summary["copies_good"] >= NEEDED_COPIES
    print(json.dumps(summary, indent=2))
    return summary


def remove(_=None):
    if not HOME.exists():
        fail("not installed")
    before, options, started = load("before.json"), load("options.json"), time.monotonic()
    folder = Path(options["copies"])
    if folder.exists() or folder.is_symlink():
        try:
            drive(options)
        except (RuntimeError, OSError):
            fail(f"the folder for copies cannot be proven to be this trial's. Nothing was removed: {folder}")
    elif run("findmnt", "-n", "-o", "UUID", "-T", folder.parent, check=False).strip() != options["uuid"]:
        fail("connect the drive for copies first, so that nothing is left on it")
    user_services("disable", "--now", PROBE, COPY, DEVICE, check=False)
    compose("--profile", "restore", "down", "--volumes", "--remove-orphans", "--timeout", "30")
    run("docker", "image", "rm", SERVER_IMAGE, IDENTITY_IMAGE, check=False)
    pulled = [line.split("image:")[1].strip() for line in (HOME / "compose.yaml").read_text().splitlines() if "@sha256:" in line]
    for name in pulled:  # Only what was not here before the trial.
        if name.replace("docker.io/library/", "") not in before["images"]:
            run("docker", "image", "rm", name, check=False)
    for name in UNIT_FILES:
        (UNITS / name).unlink(missing_ok=True)
    user_services("daemon-reload")
    user_services("reset-failed", *UNIT_FILES, check=False)
    if folder.exists():
        shutil.rmtree(folder)
    shutil.rmtree(HOME)
    after = surroundings()
    gone = {key: sorted(set(before[key]) - set(after[key])) for key in before}
    new = {key: sorted(set(after[key]) - set(before[key])) for key in before}
    left = [str(p) for p in (HOME, folder, *(UNITS / n for n in UNIT_FILES)) if p.exists()]
    left += run("docker", "ps", "-aq", "--filter", f"label=com.docker.compose.project={PREFIX}").split()
    left += run("docker", "image", "ls", "-q", SERVER_IMAGE).split() + run("docker", "image", "ls", "-q", IDENTITY_IMAGE).split()
    if left:
        fail(f"left behind: {left}")
    print(json.dumps({"removed_in_seconds": round(time.monotonic() - started), "no_longer_here": gone, "new_here": new}))
    return new, gone


# --- Pass or fail -------------------------------------------------------------

@contextmanager
def step(name):
    began = time.monotonic()
    yield
    print(f"PASS {name} ({time.monotonic() - began:.0f}s)", flush=True)


def check(args):
    if user_services("is-active", PROBE, check=False).strip() == "active":
        fail("pause the regular alerts first: systemctl --user stop " + PROBE)
    with step("an allowed alert reaches the device, and one that was not allowed stays in the inbox"):
        hidden, shown = send(NOT_ALLOWED), send()
        assert received(shown) is not None, "the alert did not arrive"
        with visit(READER) as reader:
            both = ids(inbox(reader.token)[0])
        assert hidden in both and shown in both
        assert not any(line["id"] == hidden and line["by"] == "stream" for line in lines("received.jsonl"))
    with step("strangers, wrong permissions and anonymous calls are refused"):
        for path in ("/v1/notifications", "/v1/delivery-consents", "/v1/devices"):
            assert call("GET", path)[0] == 401 and call("GET", path, "opaque")[0] == 401
        with visit(OUTSIDER) as outsider, visit(NEIGHBOUR) as neighbour, visit(READER) as reader:
            for path in ("/v1/notifications", "/v1/delivery-consents", "/v1/devices"):
                assert call("GET", path, outsider.token)[0] == 403
            status, answer = call("GET", "/v1/notifications", neighbour.token)
            assert status == 200 and answer["events"] == [], "a neighbour saw something"
            assert call("GET", "/v1/devices", neighbour.token)[0] == 403
            alert = {"topic": ALLOWED, "payload": {"body": "x"}}
            assert call("POST", "/v1/notifications", reader.token, alert, "k")[0] == 403, "a person published"
            assert call("GET", "/v1/notifications", door_token())[0] == 403, "a service read an inbox"
            assert call("GET", "/v1/notifications", reader.tokens["id_token"])[0] == 401
    with step("signing out ends access at once"):
        leaving = arrive(READER)
        assert call("GET", "/v1/notifications", leaving.token)[0] == 200
        watching = Stream(leaving.token, register(leaving.token), lambda event: None)
        watching.start()
        signed_out = time.monotonic()
        leaving.leave()
        assert call("GET", "/v1/notifications", leaving.token)[0] == 401
    # Before the outages, because those close every connection anyway.
    if args.expiry:
        with step("an open connection ends within five minutes of signing out"):
            assert watching.ended.wait(max(1, 305 - (time.monotonic() - signed_out))), "the connection is still open"
    for part, status in (("identity", 503), ("notify", 0), ("database", 503)):
        with step(f"stopping {part} causes refusals, then everything recovers"):
            person = arrive(READER)
            compose("stop", part)
            answers = {call("GET", "/v1/notifications", person.token)[0] for _ in range(3)}
            assert answers == {status}, answers
            compose("start", part)
            if part == "identity":
                identity_up()
            assert received(send(), 120) is not None, "alerts did not come back"
    for part in (*PARTS, DEVICE):
        with step(f"{part.removeprefix(PREFIX + '-').removesuffix('.service')} comes back by itself after a sudden crash, and no alert is lost or doubled"):
            sent, busy = [], threading.Event()

            def keep_sending(sent=sent, busy=busy):
                while not busy.is_set():
                    sent.append(send())
                    time.sleep(0.3)
            sender = threading.Thread(target=keep_sending, daemon=True)
            sender.start()
            time.sleep(1.5)
            crash(part)
            time.sleep(3)
            busy.set()
            sender.join(240)
            assert not sender.is_alive() and len(sent) >= 2, "nothing was sent around the crash"
            assert received(send(), 120) is not None
            assert all(received(event, 90) is not None for event in sent), "an alert did not reach the device"
            counts = exactly_once()
            assert not (counts["lost"] or counts["twice"] or counts["unknown"]), counts
    with step("a copy of the running database works as a new Notify"):
        copy_now()
    with step("only this machine can reach the trial"):
        before, now = load("before.json"), surroundings()
        ours = {address for address in now["listeners"] if address.rsplit(":", 1)[1] in ("18853", "18855", "18857")}
        assert ours == {"127.0.0.1:18853", "127.0.0.1:18855"}, ours
        # Other work can change these on a shared computer, so there they are only shown.
        others = {"new listeners": set(now["listeners"]) - set(before["listeners"]) - ours, "new failed services": set(now["failed"]) - set(before["failed"]),
                  **{"missing " + key: set(before[key]) - set(now[key]) for key in ("containers", "networks", "images")}}
        others = {what: sorted(names) for what, names in others.items() if names}
        assert not (args.alone and others), others
        if others:
            print("Changed on this computer since the installation, not judged:", json.dumps(others), flush=True)
        image = next(line.split("image:")[1].strip() for line in (HOME / "compose.yaml").read_text().splitlines() if "/postgres@sha256:" in line)

        def reaches_internet(network):
            # Without --init, this image runs the command as the first process, which timeout cannot stop.
            name = PREFIX + "-reach"
            try:
                return subprocess.run(["docker", "run", "--init", "--name", name, "--network", network, "--entrypoint", "timeout", image, "-s", "KILL", "5", "bash", "-c", "</dev/tcp/1.1.1.1/443"], capture_output=True, timeout=60).returncode == 0
            finally:
                run("docker", "rm", "--force", "--volumes", name, check=False)
        assert reaches_internet("bridge"), "this test cannot tell, because the internet is down"
        assert not reaches_internet(PREFIX + "_entrance"), "the containers can reach the internet"
    with step("the logs name nobody and hold no secret or alert"):
        assert names_and_secrets() == [], names_and_secrets()
    print("ALL CHECKS PASSED", flush=True)


def register(token):
    device_id = str(uuid.uuid4())
    status, _ = patiently("PUT", f"/v1/devices/{device_id}", token, {"name": "Second device"})
    assert status == 201, status
    return device_id


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest="command", required=True)
    installing = commands.add_parser("install")
    installing.add_argument("--identity-zip", required=True, help="Identity's server ZIP, built from the revision in the trial record")
    installing.add_argument("--identity-source", required=True, help="a checkout of that same revision")
    installing.add_argument("--kopia", required=True, help="the Kopia program")
    installing.add_argument("--copies", required=True, help="a new folder for encrypted copies, on the backup drive")
    installing.add_argument("--copies-drive", required=True, help="the UUID of that drive")
    installing.add_argument("--min-memory-gb", type=float, default=1.5)
    installing.add_argument("--min-disk-gb", type=float, default=25)
    installing.add_argument("--small-drive", action="store_true", help="for a rehearsal only: skip the free space limit of the copies drive")
    commands.add_parser("start").add_argument("--watch", action="store_true")
    checking = commands.add_parser("check")
    checking.add_argument("--expiry", action="store_true")
    checking.add_argument("--alone", action="store_true", help="nothing else uses this computer, so any other change on it is a failure")
    for name in ("device", "probe", "copy", "report", "stop", "remove"):
        commands.add_parser(name)
    args = parser.parse_args()
    {"install": install, "start": start, "check": check, "device": device, "probe": probe, "copy": copy, "report": report, "stop": stop, "remove": remove}[args.command](args)


if __name__ == "__main__":
    main()
