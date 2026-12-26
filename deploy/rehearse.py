#!/usr/bin/env python3
"""Rehearse the installation on a disposable GitHub-hosted machine, next to a real GoreeCloud Identity.

Made-up people only. Both host names lead to this machine, so no visitor, public address or public
certificate is involved. NOTIFY_IDENTITY_SOURCE names a checkout of GoreeCloud Identity with its server built.
"""
import base64
import hashlib
from html.parser import HTMLParser
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import uuid

HERE, IDENTITY = Path(__file__).resolve().parent, Path(os.environ.get("NOTIFY_IDENTITY_SOURCE", "/nowhere")).resolve()
sys.dont_write_bytecode = True
sys.path[:0] = [str(IDENTITY / "deploy"), str(IDENTITY / "tools")]
import rehearse as house  # noqa: E402  Identity's own rehearsal
import identity  # noqa: E402
from access_token_fixture import test_service  # noqa: E402

HOST, WEB, FAMILY = "notify.goreecloud.com", "notify-rehearsal-web", "notify-rehearsal-family"
HOME = Path.home() / ".local/share/goreecloud/notify"
ISSUER = f"https://{house.HOST}/realms/{identity.SPACE}"
APP, CALLBACK, SENDER, TOPIC = "notify-android", "com.goreecloud.notify:/signed-in", "attic-server", "servers/backup"
SCOPES = ("openid", "notify.inbox.read", "notify.inbox.delete", "notify.consents.manage", "notify.devices.use", "offline_access")
WORDS = "The made-up backup failed"
private = []


def passed(text):
    print("PASS " + text, flush=True)


def docker(*args, ok=True):
    done = subprocess.run(["docker", *args], capture_output=True, text=True, timeout=600)
    assert done.returncode == 0 or not ok, (args[:3], done.stderr[-800:])
    return done.stdout.strip()


def tool(*args, refused=None, source=False):
    """Run one command as the owner would."""
    script = (HERE if source is True else source / "deploy" if source else HOME) / "notify.py"
    done = subprocess.run([sys.executable, "-I", "-B", str(script), *map(str, args)], capture_output=True, text=True, timeout=1500)
    if refused is None:
        assert done.returncode == 0, (args[0], done.stdout[-600:], done.stderr[-2500:])
    else:
        assert done.returncode and refused in done.stdout + done.stderr and "Traceback" not in done.stderr, (args[0], refused, done.stdout[-600:], done.stderr[-900:])
    return done.stdout


def version(folder, name, *changes, **texts):
    """A made-up later version: this source with more database changes, or with a changed file."""
    tree = folder / name
    shutil.copytree(HERE.parent, tree, ignore=shutil.ignore_patterns(".git", ".identity", "bin", "obj", "clients"))
    for number in changes:
        (tree / f"storage/postgres/{number}-made-up.sql").write_text(f"BEGIN;\nCREATE TABLE notify.made_up_{number}(x integer);\nCOMMIT;\n")
    for path, (old, new) in texts.get("edits", {}).items():
        text = (tree / path).read_text()
        assert text.count(old) == 1, path
        (tree / path).write_text(text.replace(old, new))
    return tree


def made_up():
    return docker("exec", "goreecloud-notify-database-1", "psql", "-U", "postgres", "-d", "notify", "-Atc", "SELECT string_agg(relname, ',' ORDER BY relname) FROM pg_class WHERE relname LIKE 'made_up%'")


def image():
    return docker("inspect", "goreecloud-notify-server-1", "--format", "{{.Image}}")


def until(good, seconds, label):
    end = time.monotonic() + seconds
    while not (found := good()):
        assert time.monotonic() < end, "timeout: " + label
        time.sleep(0.5)
    return found


class Web:
    """The web server of the real server, with both generated parts and its own private authority."""

    def __init__(self, folder):
        self.remove()
        (folder / "Caddyfile").write_text("{\n\tlocal_certs\n\tskip_install_trust\n\tadmin off\n}\n" + (identity.HOME / "identity.caddy").read_text() + (HOME / "notify.caddy").read_text())
        (folder / "Caddyfile").chmod(0o644)
        docker("run", "--detach", "--name", WEB, "--network", FAMILY, "--volume", f"{folder}/Caddyfile:/etc/caddy/Caddyfile:ro", house.CADDY)
        for name in (identity.NETWORK, "goreecloud-notify-ingress"):
            docker("network", "connect", name, WEB)
        docker("network", "connect", "--alias", house.HOST, identity.SERVICES, WEB)
        self.address = docker("inspect", WEB, "--format", '{{(index .NetworkSettings.Networks "' + FAMILY + '").IPAddress}}')
        hosts = [line for line in Path("/etc/hosts").read_text().splitlines() if "goreecloud.com" not in line] + [f"{self.address} {house.HOST} {HOST}"]
        subprocess.run(["sudo", "tee", "/etc/hosts"], input="\n".join(hosts) + "\n", text=True, stdout=subprocess.DEVNULL, check=True)
        self.root, self.certificate = folder / "root.crt", folder / "leaf.crt"

        def ready():
            self.root.write_text(docker("exec", WEB, "cat", "/data/caddy/pki/authorities/local/root.crt", ok=False))
            try:
                self.trust = ssl.create_default_context(cadata=self.root.read_text())
                for name in (HOST, house.HOST):
                    with self.trust.wrap_socket(socket.create_connection((self.address, 443), 10), server_hostname=name) as line:
                        self.certificate.write_text(ssl.DER_cert_to_PEM_cert(line.getpeercert(True)))
                return True
            except (OSError, ValueError):
                return False
        until(ready, 60, "web server")

    def ask(self, path, method="GET", body=None, headers=None, host=HOST):
        line = http.client.HTTPSConnection(host, timeout=30, context=self.trust)
        try:
            line.request(method, path, body, headers or {})
            answer = line.getresponse()
            return answer.status, answer.headers, answer.read().decode(errors="replace")
        finally:
            line.close()

    def notify(self, method, path, token=None, body=None, key=None):
        headers = {**({"Authorization": "Bearer " + token} if token else {}), **({"Content-Type": "application/json"} if body is not None else {}), **({"Idempotency-Key": key} if key else {})}
        status, _, text = self.ask(path, method, json.dumps(body) if body is not None else None, headers)
        return status, json.loads(text) if text.startswith("{") else text

    @staticmethod
    def remove():
        docker("rm", "--force", "--volumes", WEB, ok=False)


class Page(HTMLParser):
    """The forms of a page, with their hidden values and words, and all of its words."""

    def __init__(self, text):
        super().__init__()
        self.forms, self.words, self.inside = [], "", False
        self.feed(text)

    def handle_starttag(self, tag, attrs):
        found = dict(attrs)
        if tag == "form":
            self.forms.append({"id": found.get("id") or "", "action": found.get("action"), "fields": {}, "words": ""})
            self.inside = True
        elif tag == "input" and self.inside and found.get("type") == "hidden":
            self.forms[-1]["fields"][found.get("name")] = found.get("value") or ""

    def handle_endtag(self, tag):
        self.inside = self.inside and tag != "form"

    def handle_data(self, data):
        self.words += data
        if self.inside:
            self.forms[-1]["words"] += data


class Phone:
    """The Notify app: the same registration, address and requests. It has no browser, so it fills in the pages' forms."""

    def __init__(self, web, who, word, codes):
        self.web, self.jar = web, {}
        verifier, state = secrets.token_urlsafe(48), secrets.token_urlsafe(16)
        status, _, body = web.ask("/.well-known/oauth-protected-resource")
        found = json.loads(body)
        assert status == 200 and found["resource"] == "https://" + HOST and found["authorization_servers"] == [ISSUER], found
        challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
        page = self.open("GET", f"{ISSUER}/protocol/openid-connect/auth?" + urllib.parse.urlencode({
            "client_id": APP, "response_type": "code", "redirect_uri": CALLBACK, "scope": " ".join(SCOPES), "state": state, "nonce": state, "code_challenge": challenge, "code_challenge_method": "S256"}))
        page = self.send(page, "kc-form-login", username=who, password=word)
        page = self.send(page, "kc-select-try-another-way-form")
        page = self.send(page, "kc-select-credential-form", choose="ecovery")
        number = int(re.search(r"#(\d+)", page.words)[1])
        landed = self.send(page, "kc-recovery-code-login-form", recoveryCodeInput=codes[number - 1])
        assert isinstance(landed, str) and landed.startswith(CALLBACK + "?"), landed if isinstance(landed, str) else landed.words[:500]
        answer = {k: v[0] for k, v in urllib.parse.parse_qs(urllib.parse.urlsplit(landed).query).items()}
        assert answer["state"] == state and answer["iss"] == ISSUER, sorted(answer)
        self.token({"grant_type": "authorization_code", "code": answer["code"], "code_verifier": verifier, "redirect_uri": CALLBACK})
        self.id = str(uuid.uuid4())

    def open(self, method, url, fields=None):
        at = urllib.parse.urlsplit(url)
        headers = {"Accept": "text/html", "Cookie": "; ".join(f"{k}={v}" for k, v in self.jar.items()), **({"Content-Type": "application/x-www-form-urlencoded"} if fields is not None else {})}
        status, seen, body = self.web.ask(at.path + "?" + at.query, method, urllib.parse.urlencode(fields) if fields is not None else None, headers, house.HOST)
        for cookie in seen.get_all("Set-Cookie") or []:
            name, value = cookie.split(";")[0].split("=", 1)
            self.jar[name] = value
        if status in (302, 303):
            return self.open("GET", seen["Location"]) if seen["Location"].startswith(ISSUER) else seen["Location"]
        assert status == 200, (status, Page(body).words[:500])
        return Page(body)

    def send(self, page, form, choose="", **fields):
        assert isinstance(page, Page), page
        found = [f for f in page.forms if f["id"].startswith(form) and choose in f["words"]]
        assert found, (form, [f["id"] for f in page.forms], " ".join(page.words.split())[:500])
        return self.open("POST", found[0]["action"], {**found[0]["fields"], **fields})

    def token(self, fields, refused=False):
        status, _, body = self.web.ask(f"/realms/{identity.SPACE}/protocol/openid-connect/token", "POST", urllib.parse.urlencode({"client_id": APP, **fields}),
                                       {"Content-Type": "application/x-www-form-urlencoded"}, house.HOST)
        assert refused == (status != 200), (status, body[:300])
        if not refused:
            found = json.loads(body)
            self.access, self.renewal = found["access_token"], found["refresh_token"]
            private.extend([self.access, self.renewal])

    def renew(self, **more):
        self.token({"grant_type": "refresh_token", "refresh_token": self.renewal}, **more)

    def call(self, method, path, body=None):
        return self.web.notify(method, path, self.access, body)

    def alerts(self):
        status, body = self.call("GET", "/v1/notifications")
        assert status == 200, (status, body)
        return [e["payload"]["body"] for e in body["events"]]


class Listening(threading.Thread):
    """The phone's open connection, through the web server."""

    def __init__(self, phone):
        super().__init__(daemon=True)
        self.line = http.client.HTTPSConnection(HOST, timeout=120, context=phone.web.trust)
        self.line.request("GET", f"/v1/devices/{phone.id}/stream", headers={"Authorization": "Bearer " + phone.access})
        self.answer, self.events = self.line.getresponse(), []
        assert self.answer.status == 200, self.answer.status
        self.start()

    def run(self):
        try:
            while line := self.answer.readline():
                if line.startswith(b"data: "):
                    self.events.append((time.monotonic(), json.loads(line[6:])))
        except (OSError, ValueError, http.client.HTTPException):
            pass


class Sender:
    """The real sender for servers, with nothing but its settings file and secret."""

    def __init__(self, folder, web):
        self.settings = folder / "sender.json"
        self.settings.write_text(json.dumps({"notify": "https://" + HOST, "issuer": ISSUER, "clientId": SENDER, "secretFile": str(HOME / "state/sender-secrets" / SENDER),
                                             "rootCertificate": str(web.root), "waitingFolder": str(folder / "waiting")}))
        self.settings.chmod(0o600)

    def __call__(self, *args):
        done = subprocess.run([sys.executable, "-B", str(HERE.parent / "clients/sender/gc_notify.py"), "--settings", str(self.settings), *args], capture_output=True, text=True, timeout=120)
        return done.returncode, (done.stdout + done.stderr)[-500:]

    def send(self, text):
        return self("send", "--topic", TOPIC, "--title", "Backup", "--body", text)


def trust(web):
    """A real installation uses a public certificate and does not need this."""
    file = HOME / "state/server/identity-ca.crt"
    file.touch(mode=0o600)
    file.write_text(web.root.read_text())


def running():
    """Healthy, connected to Identity, and answering through the web server."""
    until(lambda: docker("inspect", "-f", "{{.State.Health.Status}}", "goreecloud-notify-server-1", ok=False) == "healthy", 180, "Notify is healthy: " + docker("logs", "--tail", "20", "goreecloud-notify-server-1", ok=False))
    tool("check")


def live():
    """The registration as Identity keeps it."""
    admin = identity.operator()
    found = {c["clientId"]: c for c in admin.get("/clients") if c["clientId"] in ("notify-api", APP, SENDER)}
    return {name: {"id": c["id"], "enabled": c["enabled"], "public": c["publicClient"], "callbacks": c["redirectUris"], "service": c["serviceAccountsEnabled"], "browser": c["standardFlowEnabled"],
                   "password": c["directAccessGrantsEnabled"], "implicit": c["implicitFlowEnabled"], "everything": c["fullScopeAllowed"], "sign-in": c.get("clientAuthenticatorType"),
                   "default": sorted(c["defaultClientScopes"]), "optional": sorted(c["optionalClientScopes"]), "claims": sorted(m["name"] for m in c.get("protocolMappers", []))} for name, c in found.items()}


def check_logs(*names):
    known = {"a name": "alex", "an email address": "example.invalid", "a token": "eyJ", "the alert": WORDS, "the sender's secret": private[0], **{f"secret {n}": v for n, v in enumerate(private)}}
    for name in names:
        done = subprocess.run(["docker", "logs", name], capture_output=True, text=True)
        assert len(done.stdout + done.stderr) > 50, name
        found = [kind for kind, value in known.items() if value in done.stdout + done.stderr]
        assert not found, f"the log of {name} holds {found}"


def notify(folder):
    before = house.surroundings()
    install = ["install", "--host", HOST, "--issuer", ISSUER, "--identity-network", identity.SERVICES]
    tool("install", "--host", "https://" + HOST, "--issuer", ISSUER, source=True, refused="host only")
    tool("install", "--host", HOST, "--issuer", ISSUER, "--identity-network", "nowhere", source=True, refused="does not exist")
    assert house.surroundings() == before and not HOME.exists()
    tool(*install, source=True)
    tool(*install, source=True, refused="already exists")
    tool("start", refused="first run")
    web = Web(folder)
    trust(web)
    tool("add-person", "alex", refused="no account")
    house.tool("add", "alex", "alex@example.invalid", "Alex", "Made-Up")
    house.tool("add", "blair", "blair@example.invalid", "Blair", "Made-Up")
    with test_service(["node", str(IDENTITY / "tools/sign-in-browser.mjs")], {"callback": "https://unused.invalid/", "at": f"{house.HOST}:443 {web.address}:443"}, web.certificate) as service:
        word, codes = house.Browsers(service).enroll("home", "alex")
        private.extend([word, *codes])
    tool("register")
    first = live()
    assert first["notify-api"] | {"id": 0} == {"id": 0, "enabled": True, "public": False, "callbacks": [], "service": False, "browser": False, "password": False, "implicit": False, "everything": False,
                                               "sign-in": "client-jwt", "default": [], "optional": [], "claims": []}, first
    assert first[APP] | {"id": 0, "sign-in": 0} == {"id": 0, "enabled": True, "public": True, "callbacks": [CALLBACK], "service": False, "browser": True, "password": False, "implicit": False, "everything": False,
                                                    "sign-in": 0, "default": ["basic"], "optional": sorted(SCOPES[1:]), "claims": first[APP]["claims"]}, first
    house.tool("check")
    passed("Identity knows Notify and its app, with nothing more than they need, and its own rules are unchanged")

    tool("add-person", "alex")
    tool("add-person", "blair")
    tool("add-person", "alex", refused="already")
    tool("start")
    running()
    for name in docker("inspect", "goreecloud-notify-server-1", "--format", "{{range $name, $_ := .NetworkSettings.Networks}}{{$name}} {{end}}").split():
        assert docker("network", "inspect", name, "--format", "{{.Internal}}") == "true", name
    passed("Notify runs, signed in to Identity with its own key, and cannot reach the internet")

    for path in ("/", "/health/live", "/health/ready/x", "/metrics", "/v2/notifications", "/.well-known/other", "/v1/../health/live"):
        assert web.ask(path)[0] in (400, 404), path
    assert web.ask("/health/ready")[::2] == (200, '{"status":"ready"}')
    for token in (None, "x" * 60, "eyJhbGciOiJub25lIn0.e30."):
        answer = web.notify("GET", "/v1/notifications", token)
        assert answer[0] == 401, (token, answer)
    status, headers, _ = web.ask("/v1/notifications")
    assert "Kestrel" not in str(headers) and headers["Strict-Transport-Security"]
    assert "->" not in docker("ps", "--filter", "name=goreecloud-notify", "--format", "{{.Ports}}")
    at = docker("inspect", "goreecloud-notify-database-1", "--format", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}")
    assert subprocess.run(["docker", "exec", WEB, "nc", "-z", "-w", "2", at, "5432"], capture_output=True).returncode, "the web server reaches the database"
    passed("strangers get nothing, no port is published, and the web server cannot reach the database")

    phone = Phone(web, "alex", word, codes)
    claims = json.loads(base64.urlsafe_b64decode(phone.renewal.split(".")[1] + "=="))
    assert claims["typ"] == "Offline", claims["typ"]
    assert phone.alerts() == [] and phone.call("PUT", f"/v1/devices/{phone.id}", {"name": "Phone"})[0] == 201
    passed("a person signs in from the app's own registration and stays signed in")

    tool("add-sender", SENDER, "--title", "Attic server", "--topic", TOPIC, "--to", "casey", refused="does not use")
    tool("add-sender", APP, "--title", "Attic server", "--topic", TOPIC, "--to", "alex", refused="an ID has")
    tool("add-sender", "identity-page", "--title", "Attic server", "--topic", TOPIC, "--to", "alex", refused="already uses that ID")
    tool("add-sender", SENDER, "--title", "Attic server", "--topic", TOPIC, "--to", "alex")
    private.insert(0, (HOME / "state/sender-secrets" / SENDER).read_text().strip())
    running()
    second = live()
    assert {name: second[name] for name in first} == first and second[SENDER]["service"] and not second[SENDER]["public"], second
    phone.renew()
    sender = Sender(folder, web)
    assert sender("check")[0] == 0, sender("check")
    assert sender.send(WORDS + " before")[0] == 0
    sources = phone.call("GET", "/v1/delivery-consents")[1]["consents"]
    assert [s["publisher"]["name"] for s in sources] == ["Attic server"], sources
    listening = Listening(phone)
    assert phone.call("PUT", "/v1/delivery-consents", {"publisher": sources[0]["publisher"]["id"], "topic": TOPIC, "enabled": True})[0] == 200
    began = time.monotonic()
    code, said = sender.send(WORDS)
    assert code == 0, said
    until(lambda: listening.events, 20, "the alert on the phone")
    alert = listening.events[0][1]
    assert [e["payload"]["body"] for _, e in listening.events] == [WORDS]
    # Without this, Notify delivers it again.
    assert phone.call("POST", f"/v1/devices/{phone.id}/confirmations", {"eventId": alert["eventId"], "generation": alert["generation"]}) == (200, {"confirmed": True})
    passed(f"a server's alert reaches the phone through the web server, {listening.events[0][0] - began:.1f}s after it was sent, and only after the person allowed it")

    # The person tries it out. The alert is then deleted, because the counts below are about the server's alerts.
    code, sent = phone.call("POST", "/v1/devices/test-alert")
    assert code == 201 and sent["created"], (code, sent)
    until(lambda: len(listening.events) == 2, 20, "the test alert on the phone")
    alert = listening.events[1][1]
    assert (alert["eventId"], alert["publisher"]["name"], alert["payload"]["title"]) == (sent["eventId"], "Notify", "Test alert"), alert
    assert phone.call("POST", f"/v1/devices/{phone.id}/confirmations", {"eventId": alert["eventId"], "generation": alert["generation"]}) == (200, {"confirmed": True})
    assert phone.call("POST", "/v1/notifications/delete", {"eventIds": [alert["eventId"]]}) == (200, {"deleted": 1})
    assert [s["publisher"]["name"] for s in phone.call("GET", "/v1/delivery-consents")[1]["consents"]] == ["Attic server"]
    passed("a person sends a test alert to their own phone")

    # Someone changes the registration by hand. Registering again repairs it and signs nobody out.
    with identity.full_access() as admin:
        at = "/" + identity.SPACE + "/clients/" + second[APP]["id"]
        record = json.loads(admin(at))
        admin(at, method="PUT", payload={**record, "redirectUris": ["https://evil.invalid/*"], "directAccessGrantsEnabled": True}, expected=(204,))
    assert live() != second
    tool("register")
    assert live() == second
    phone.renew()
    assert len(phone.alerts()) == 2
    passed("registering again repairs a changed registration and signs nobody out")

    docker("kill", "--signal", "KILL", "goreecloud-notify-database-1")
    docker("restart", "goreecloud-identity-identity-1", "goreecloud-notify-server-1", "goreecloud-notify-database-1")
    identity.healthy()
    running()
    phone.renew()
    assert len(phone.alerts()) == 2
    passed("everything comes back after a database crash and a restart")

    # A backup, a lost server and a new one.
    tool("backup")
    saved, = sorted((HOME.parent / "notify-backups").glob("20*"))
    assert all(p.stat().st_mode & 0o077 == 0 for p in (saved, *saved.iterdir()))
    assert sender.send(WORDS + " after the backup")[0] == 0
    logs = ("goreecloud-notify-server-1", "goreecloud-notify-database-1", WEB)
    check_logs(*logs)
    passed("the logs hold no name, alert, secret or sign-in")
    tool("restore", saved, refused="new installation")
    tool("remove", "--confirm", "notify.example.org", refused="deletes every alert")
    tool("remove", "--confirm", HOST, refused="first disconnect")
    web.remove()
    tool("remove", "--confirm", HOST)
    assert not HOME.exists() and house.surroundings() == before, "something was left behind"
    later = version(folder, "later", "901")
    tool(*install, source=later)
    damaged = folder / "damaged"
    subprocess.run(["cp", "-r", str(saved), str(damaged)], check=True)
    with open(damaged / "database.tar", "r+b") as file:
        file.seek(5_000_000)
        file.write(b"x")
    tool("restore", damaged, refused="is damaged")
    newer = folder / "newer-backup"
    subprocess.run(["cp", "-r", str(saved), str(newer)], check=True)
    manifest = json.loads((newer / "manifest.json").read_text())
    assert manifest["migrations"][-1] == "013-test-alert.sql", manifest
    (newer / "manifest.json").write_text(json.dumps({**manifest, "migrations": [*manifest["migrations"], "999-future.sql"]}))
    tool("restore", newer, refused="newer version")
    tool("restore", saved)
    assert made_up() == "made_up_901", made_up()
    phone.web = web = Web(folder)
    trust(web)
    tool("register")
    tool("start")
    running()
    phone.renew()
    assert sorted(phone.alerts()) == sorted([WORDS + " before", WORDS]), phone.alerts()
    sender, listening = Sender(folder, web), Listening(phone)
    assert sender.send(WORDS + " again")[0] == 0
    until(lambda: listening.events, 20, "an alert after the restore")
    found = [e["payload"]["body"] for _, e in listening.events]
    assert found == [WORDS + " again"], found
    passed("a newer installation takes over an older backup, and the phone goes on without a new sign-in")

    # Updates: one that works, one that belongs elsewhere and one that does not start.
    old = image()
    tool("update", refused="new source")
    tool("update", source=True, refused="901-made-up.sql is missing")
    assert image() == old and made_up() == "made_up_901"
    # Another label makes another image, as real changes would.
    said = tool("update", source=version(folder, "latest", "901", "902", edits={"src/Notify.Server/Containerfile": ("EXPOSE 8443", 'EXPOSE 8443\nLABEL made-up="latest"')}))
    assert "902-made-up.sql" in said and "901" not in said.split("Database changes")[1], said
    running()
    new = image()
    assert new != old and made_up() == "made_up_901,made_up_902"
    phone.renew()
    count, listening = len(phone.alerts()), Listening(phone)
    assert count == 3 and sender.send(WORDS + " updated")[0] == 0
    until(lambda: listening.events, 20, "an alert after the update")
    broken = version(folder, "broken", "901", "902", "903", edits={"src/Notify.Server/Containerfile": ('CMD ["run",', 'CMD ["made-up",')})
    tool("update", source=broken, refused="the previous one runs again")
    running()
    assert image() == new and made_up() == "made_up_901,made_up_902,made_up_903"
    phone.renew()
    assert len(phone.alerts()) == 4
    tool("check")
    passed("an update keeps every alert and sign-in, and one that does not start gives way to the version before it")

    # Taking access away.
    kept = json.loads(sender.settings.read_text())
    secret = folder / "kept-secret"
    secret.write_text(private[0])
    secret.chmod(0o600)
    sender.settings.write_text(json.dumps({**kept, "secretFile": str(secret)}))
    tool("remove-person", "alex", refused="first remove the senders")
    tool("remove-sender", SENDER)
    running()
    assert sender.send(WORDS + " too late")[0] != 0
    tool("register")
    assert live()[SENDER]["enabled"] is False
    tool("add-sender", SENDER, "--title", "Attic again", "--topic", TOPIC, "--to", "alex", refused="was already there")
    phone.renew()
    assert len(phone.alerts()) == 4
    tool("remove-person", "alex")
    running()
    assert phone.call("GET", "/v1/notifications")[0] == 403
    passed("a removed sender and a removed person are refused at once")
    check_logs(*logs)
    web.remove()
    tool("stop")
    tool("remove", "--confirm", HOST)
    assert not HOME.exists() and house.surroundings() == before, "something was left behind"
    passed("removed with nothing left behind except the backups")


def main():
    if os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted":
        sys.exit("The rehearsal runs only on a disposable hosted machine")
    archive, = (IDENTITY / "engines/keycloak/quarkus/dist/target").glob("*.zip")
    house.tool("install", "--host", house.HOST, "--identity-zip", archive, "--client-key", os.environ["IDENTITY_CLIENT_KEY"], "--entrance", os.environ["IDENTITY_ENTRANCE"], source=True)
    house.tool("start")
    docker("network", "create", FAMILY)
    with tempfile.TemporaryDirectory() as folder:
        try:
            notify(Path(folder))
        except BaseException:
            print("The web server said:\n" + subprocess.run(["docker", "logs", "--tail", "15", WEB], capture_output=True, text=True).stderr[-3000:], flush=True)
            raise
        finally:
            Web.remove()


if __name__ == "__main__":
    main()
