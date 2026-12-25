#!/usr/bin/env python3
"""End-to-end test of the Notify server image with a real database and a throwaway Identity engine.

Needs Docker, openssl and Python 3 on an authorized test computer: python3 tests/server/run.py
Everything is synthetic, listens on loopback only, and is removed afterwards. Never point it at a real service.
"""
import base64
import hashlib
import html.parser
import http.client
import http.cookiejar
import json
import os
import secrets
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
POSTGRES = "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d"
# Upstream 26.8.4, the version that GoreeCloud Identity's engine is built from.
KEYCLOAK = "quay.io/keycloak/keycloak@sha256:2fb894a2f22d48cecaf538fa7c552e6cbd8958dbd4f39f5c2718fbdf37778b17"
RUN = "notify-server-test-" + secrets.token_hex(4)
CALLBACK = "http://127.0.0.1:18772/callback"
PUBLISH, READ, DELETE, CONSENT, DEVICES = ("notify.events.publish", "notify.inbox.read", "notify.inbox.delete",
                                          "notify.consents.manage", "notify.devices.use")
PEOPLE = {"alex": str(uuid.uuid4()), "blair": str(uuid.uuid4())}
TENANT, PUBLISHER, TOPIC, CONTENT = str(uuid.uuid4()), str(uuid.uuid4()), "home/door", "Synthetic door alert " + secrets.token_hex(6)
checks = 0


def check(good, label):
    global checks
    if not good:
        raise SystemExit("FAIL " + label)
    checks += 1
    print("PASS server " + label, flush=True)


def docker(*args, feed=None, ok=True, timeout=600):
    result = subprocess.run(["docker", *args], input=feed, capture_output=True, text=True, timeout=timeout)
    if ok and result.returncode:
        raise SystemExit(f"docker {args[0]} failed: {result.stderr[-1500:]}")
    return result


def until(good, seconds, label):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if good():
            return
        time.sleep(0.25)
    raise SystemExit("FAIL waiting: " + label)


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


work = Path(tempfile.mkdtemp(prefix=RUN))
os.chmod(work, 0o700)
etc = work / "etc"
(etc / "passwords").mkdir(parents=True)
port, identity_port = free_port(), free_port()
issuer = f"https://localhost:{identity_port}/realms/family"
sent = []  # Every token and secret, to prove that no log holds one.


def openssl(*args):
    subprocess.run(["openssl", *args], check=True, capture_output=True)


def certificate(name):
    """A server certificate for localhost from this run's own authority."""
    openssl("req", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=" + name, "-keyout", str(work / f"{name}.key"), "-out", str(work / f"{name}.csr"))
    (work / "ext").write_text("subjectAltName=DNS:localhost,IP:127.0.0.1\nextendedKeyUsage=serverAuth\nbasicConstraints=critical,CA:false\n"
                            "keyUsage=critical,digitalSignature,keyEncipherment\nsubjectKeyIdentifier=hash\nauthorityKeyIdentifier=keyid\n")
    openssl("x509", "-req", "-in", str(work / f"{name}.csr"), "-CA", str(etc / "ca.crt"), "-CAkey", str(work / "ca.key"), "-CAcreateserial",
            "-days", "1", "-extfile", str(work / "ext"), "-out", str(work / f"{name}.crt"))


def trusted():
    """Trusts this run's authority only, with the strict rules that newer Python versions apply by default."""
    context = ssl.create_default_context(cafile=etc / "ca.crt")
    context.verify_flags |= ssl.VERIFY_X509_STRICT
    return context


def use_certificate(name):
    shutil.copy(work / f"{name}.crt", etc / "tls.crt")
    shutil.copy(work / f"{name}.key", etc / "tls.key")


def psql(sql):
    return docker("exec", "-i", RUN + "-db", "psql", "-X", "-q", "-At", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "notify", feed=sql).stdout.strip()


# Every purpose has its own database login and password.
LOGINS = {"publisher": "notify_publisher", "worker": "notify_worker", "housekeeper": "notify_worker"}
for person in PEOPLE:
    LOGINS |= {f"{person}_{kind}": "notify_recipient" for kind in ("read", "delete", "consent", "devices")}


def password(login):
    value = secrets.token_urlsafe(32)
    (etc / "passwords" / login).write_text(value + "\n")
    sent.append(value)
    return value


def start_database():
    docker("create", "--name", RUN + "-db", "--network", RUN, "-p", f"127.0.0.1:{port}:{port}", "-p", f"127.0.0.1:{identity_port}:{identity_port}",
           "--pids-limit", "256", "--memory", "512m", "--security-opt", "no-new-privileges", "-e", "POSTGRES_HOST_AUTH_METHOD=trust", "-e", "POSTGRES_DB=notify",
           POSTGRES, "-c", "listen_addresses=127.0.0.1", "-c", "log_statement=none")
    docker("start", RUN + "-db")
    until(lambda: docker("exec", RUN + "-db", "sh", "-c", 'test "$(cat /proc/1/comm)" = postgres && pg_isready -q -h 127.0.0.1 -d notify -U postgres', ok=False).returncode == 0, 60, "database")
    data = "/var/lib/postgresql/data/"
    for source, target in (("db.crt", "server.crt"), ("db.key", "server.key")):
        docker("cp", str(work / source), f"{RUN}-db:{data}{target}")
    docker("exec", "-u", "0", RUN + "-db", "sh", "-ec", f"cd {data}; chown postgres:postgres server.crt server.key; chmod 600 server.key")
    docker("exec", "-i", "-u", "postgres", RUN + "-db", "sh", "-c", f"cat > {data}pg_hba.conf",
           feed="local all postgres trust\nlocal replication postgres trust\nhostssl notify all 127.0.0.1/32 scram-sha-256\nhostnossl all all 127.0.0.1/32 reject\n")
    for file in sorted((ROOT / "storage/postgres").glob("[0-9]*.sql")):
        psql(file.read_text())
    sql = ["SET password_encryption='scram-sha-256';"]
    sql += [f"CREATE ROLE {login} LOGIN PASSWORD '{password(login)}' IN ROLE {group};" for login, group in LOGINS.items()]
    sql.append(f"INSERT INTO notify_access.publisher_profile VALUES('{TENANT}','{PUBLISHER}','Front door');")
    for person, recipient in PEOPLE.items():
        for kind, column in (("read", None), ("delete", "delete_events"), ("consent", "manage_consent"), ("devices", "use_devices")):
            extra, value = (f",{column}", ",true") if column else ("", "")
            sql.append(f"INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active{extra}) SELECT oid,rolname,'{TENANT}','{recipient}',true{value} FROM pg_roles WHERE rolname='{person}_{kind}';")
    sql.append(f"INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent) SELECT oid,rolname,'{TENANT}','{PEOPLE['alex']}','{TOPIC}','{PUBLISHER}',true,true FROM pg_roles WHERE rolname='publisher';")
    sql += [f"INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active,purge) SELECT oid,rolname,'{TENANT}',true,{purge} FROM pg_roles WHERE rolname='{login}';" for login, purge in (("worker", "false"), ("housekeeper", "true"))]
    psql("\n".join(sql))
    for setting in ("ssl='on'", "ssl_cert_file='server.crt'", "ssl_key_file='server.key'"):
        psql("ALTER SYSTEM SET " + setting)
    psql("SELECT pg_reload_conf()")
    until(lambda: psql("SHOW ssl") == "on", 15, "database TLS")


class Form(html.parser.HTMLParser):
    action = None

    def handle_starttag(self, tag, attributes):
        if tag == "form" and self.action is None:
            self.action = dict(attributes).get("action")


class Stay(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def make_key(path):
    """A P-256 key in the format of Identity's client-key command. Returns the public half for the registration."""
    openssl("genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256", "-out", str(path))
    path.chmod(0o600)
    sent.append("".join(path.read_text().split("\n")[1:3]))
    point = subprocess.run(["openssl", "pkey", "-in", str(path), "-pubout", "-outform", "DER"], check=True, capture_output=True).stdout[-64:]

    def text(data):
        return base64.urlsafe_b64encode(data).decode().rstrip("=")
    named = {"crv": "P-256", "kty": "EC", "x": text(point[:32]), "y": text(point[32:])}
    return {**named, "kid": text(hashlib.sha256(json.dumps(named, separators=(",", ":"), sort_keys=True).encode()).digest()), "alg": "ES256", "use": "sig"}


class Identity:
    """A disposable engine with one Space. The records follow Identity's generator, integrations/oidc/service_access.py."""

    def __init__(self):
        self.tls = trusted()
        self.admin_password, self.password, self.publisher_secret = (secrets.token_urlsafe(32) for _ in range(3))
        sent.extend([self.admin_password, self.password, self.publisher_secret])

    def start(self):
        (work / "engine.env").write_text(f"KC_BOOTSTRAP_ADMIN_USERNAME=admin\nKC_BOOTSTRAP_ADMIN_PASSWORD={self.admin_password}\nKC_HOSTNAME=https://localhost:{identity_port}\n"
                                         f"KC_HTTPS_PORT={identity_port}\nKC_HTTPS_CERTIFICATE_FILE=/tls/engine.crt\nKC_HTTPS_CERTIFICATE_KEY_FILE=/tls/engine.key\nKC_HTTP_PORT=18081\n")
        (work / "engine").mkdir()
        for end in ("crt", "key"):
            shutil.copy(work / f"engine.{end}", work / "engine")
        docker("run", "-d", "--name", RUN + "-identity", "--network", f"container:{RUN}-db", "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--pids-limit", "512",
               "--memory", "1536m", "--user", f"{os.getuid()}:0", "--env-file", str(work / "engine.env"), "-v", f"{work / 'engine'}:/tls:ro", KEYCLOAK, "start-dev")

        last = ["no answer"]

        def up():
            try:
                return self.call("GET", "/realms/master/.well-known/openid-configuration") is not None
            except (urllib.error.URLError, OSError) as error:
                last[0] = str(error)
                return False
        try:
            until(up, 180, "Identity engine")
        except SystemExit as error:
            raise SystemExit(f"{error} ({last[0]})\n" + docker("logs", "--tail", "15", RUN + "-identity", ok=False).stdout) from None

    def open(self, method, url, body=None, form=None, headers=None, jar=None):
        headers, data = {"Accept": "application/json", **(headers or {})}, None
        if form is not None:
            data = urllib.parse.urlencode(form).encode()
        elif body is not None:
            data, headers["Content-Type"] = json.dumps(body).encode(), "application/json"
        handlers = [urllib.request.HTTPSHandler(context=self.tls), Stay()] + ([urllib.request.HTTPCookieProcessor(jar)] if jar is not None else [])
        try:
            return urllib.request.build_opener(*handlers).open(urllib.request.Request(url, data=data, headers=headers, method=method), timeout=30)
        except urllib.error.HTTPError as error:
            return error

    def call(self, method, path, body=None, form=None, headers=None, expected=(200, 201, 204)):
        with self.open(method, f"https://localhost:{identity_port}{path}", body, form, headers) as answer:
            text = answer.read()
            if answer.status not in expected:
                raise SystemExit(f"Identity {method} {path.split('?')[0]} answered {answer.status}")
        return json.loads(text) if text else {}

    def admin(self, method, path="", body=None):
        token = self.call("POST", "/realms/master/protocol/openid-connect/token", form={"grant_type": "password", "client_id": "admin-cli", "username": "admin", "password": self.admin_password})["access_token"]
        return self.call(method, "/admin/realms" + path, body, headers={"Authorization": "Bearer " + token})

    def set_up(self):
        def client(name, **fields):
            claim = {"name": "client-id", "protocol": "openid-connect", "protocolMapper": "oidc-hardcoded-claim-mapper", "config": {
                "claim.name": "client_id", "claim.value": name, "jsonType.label": "String", "access.token.claim": "true", "introspection.token.claim": "true"}}
            self.admin("POST", "/family/clients", {
                "clientId": name, "enabled": True, "protocol": "openid-connect", "standardFlowEnabled": False, "directAccessGrantsEnabled": False, "implicitFlowEnabled": False,
                "serviceAccountsEnabled": False, "fullScopeAllowed": False, "publicClient": False, "redirectUris": [], "webOrigins": [], "defaultClientScopes": ["basic"],
                "protocolMappers": [claim], "attributes": {"access.token.header.type.rfc9068": "true", "access.token.signed.response.alg": "RS256",
                                                            "access.token.lifespan": "300", "pkce.code.challenge.method": "S256" if fields.get("publicClient") else ""}, **fields})
        self.admin("POST", "", {"realm": "family", "enabled": True, "registrationAllowed": False, "users": [
            {"username": name, "enabled": True, "email": name + "@example.invalid", "emailVerified": True, "firstName": name.title(), "lastName": "Fixture",
             "credentials": [{"type": "password", "value": self.password, "temporary": False}]} for name in PEOPLE]})
        # Notify signs in with its own key, as Identity's profile prefers. The engine learns only the public half.
        client("notify-api", clientAuthenticatorType="client-jwt", defaultClientScopes=[], protocolMappers=[], attributes={
            "use.jwks.string": "true", "use.jwks.url": "false", "jwks.string": json.dumps({"keys": [make_key(etc / "identity.key")]}),
            "token.endpoint.auth.signing.alg": "ES256", "token.endpoint.auth.signing.max.exp": "60"})
        for scope in (PUBLISH, READ, DELETE, CONSENT, DEVICES):
            self.admin("POST", "/family/client-scopes", {"name": scope, "protocol": "openid-connect", "attributes": {"include.in.token.scope": "true"}, "protocolMappers": [
                {"name": "audience", "protocol": "openid-connect", "protocolMapper": "oidc-audience-mapper",
                 "config": {"included.client.audience": "notify-api", "access.token.claim": "true", "introspection.token.claim": "true"}}]})
        client("notify-app", publicClient=True, standardFlowEnabled=True, redirectUris=[CALLBACK], optionalClientScopes=[READ, DELETE, CONSENT, DEVICES])
        client("front-door", serviceAccountsEnabled=True, secret=self.publisher_secret, optionalClientScopes=[PUBLISH])
        self.subjects = {name: self.admin("GET", f"/family/users?exact=true&username={name}")[0]["id"] for name in PEOPLE}
        record = self.admin("GET", "/family/clients?clientId=front-door")[0]["id"]
        self.subjects["door"] = self.admin("GET", f"/family/clients/{record}/service-account-user")["id"]

    def service_token(self):
        token = self.call("POST", "/realms/family/protocol/openid-connect/token", form={
            "grant_type": "client_credentials", "client_id": "front-door", "client_secret": self.publisher_secret, "scope": PUBLISH})["access_token"]
        sent.append(token)
        return token

    def sign_in(self, name):
        """The person's own browser sign-in, with PKCE. Returns the tokens."""
        jar, verifier = http.cookiejar.CookieJar(), secrets.token_urlsafe(48)
        challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
        query = urllib.parse.urlencode({"client_id": "notify-app", "response_type": "code", "scope": " ".join(("openid", READ, DELETE, CONSENT, DEVICES)), "redirect_uri": CALLBACK,
                                        "state": "s", "code_challenge": challenge, "code_challenge_method": "S256"})
        form = Form()
        with self.open("GET", f"{issuer}/protocol/openid-connect/auth?{query}", headers={"Accept": "text/html"}, jar=jar) as page:
            form.feed(page.read().decode())
        assert form.action and form.action.startswith(issuer), "sign-in form"
        with self.open("POST", form.action, form={"username": name, "password": self.password}, headers={"Accept": "text/html"}, jar=jar) as answer:
            assert answer.status == 302, "sign-in answer"
            code = urllib.parse.parse_qs(urllib.parse.urlsplit(answer.headers["Location"]).query)["code"][0]
        tokens = self.call("POST", "/realms/family/protocol/openid-connect/token", form={
            "grant_type": "authorization_code", "client_id": "notify-app", "code": code, "code_verifier": verifier, "redirect_uri": CALLBACK})
        sent.extend([tokens["access_token"], tokens["refresh_token"]])
        return tokens

    def sign_out(self, tokens):
        self.call("POST", "/realms/family/protocol/openid-connect/logout", form={"client_id": "notify-app", "refresh_token": tokens["refresh_token"]})


def settings(identity, **changes):
    def grant(who, permission, recipient, login):
        return {"subject": identity.subjects[who], "permission": permission, "recipient": PEOPLE[recipient], "login": login}
    grants = [grant("door", PUBLISH, "alex", "publisher")]
    for person in PEOPLE:
        grants += [grant(person, permission, person, f"{person}_{kind}") for permission, kind in ((READ, "read"), (DELETE, "delete"), (CONSENT, "consent"), (DEVICES, "devices"))]
    return {"publicAddress": f"https://localhost:{port}", "listen": {"address": "0.0.0.0", "port": port, "certificate": "/etc/notify/tls.crt", "key": "/etc/notify/tls.key"},
            "identity": {"issuer": issuer, "keyFile": "/etc/notify/identity.key", "rootCertificate": "/etc/notify/ca.crt", "callers": {"notify-app": "person", "front-door": "service"}},
            "database": {"host": "localhost", "port": 5432, "name": "notify", "rootCertificate": "/etc/notify/ca.crt", "passwordDirectory": "/etc/notify/passwords"},
            "tenant": TENANT, "workerLogin": "worker", "grants": grants, "maintenance": {"login": "housekeeper", "everyHours": 24, "expireHeldAfterDays": 30}, **changes}


def save(config):
    (etc / "config.json").write_text(json.dumps(config) if not isinstance(config, str) else config)


HARDENED = ["--network", f"container:{RUN}-db", "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--pids-limit", "128", "--memory", "384m",
            "--user", f"{os.getuid()}:{os.getgid()}", "-v", f"{etc}:/etc/notify:ro"]


def server(command, *extra):
    return docker("run", "--rm", *HARDENED, *extra, RUN, command, "/etc/notify/config.json", ok=False, timeout=60)


def logs():
    result = docker("logs", RUN + "-server", ok=False)
    return result.stdout + result.stderr


def call(method, path, token=None, body=None, key=None):
    """One request with a trusted certificate. Returns status, JSON and headers."""
    connection = http.client.HTTPSConnection("localhost", port, timeout=30, context=trusted())
    headers = {"Authorization": "Bearer " + token} if token else {}
    if key:
        headers["Idempotency-Key"] = key
    if body is not None:
        headers["Content-Type"] = "application/json"
    try:
        connection.request(method, path, None if body is None else json.dumps(body), headers)
        answer = connection.getresponse()
        text = answer.read()
        return answer.status, json.loads(text) if text else {}, answer.headers
    finally:
        connection.close()


def status(*args, **more):
    try:
        return call(*args, **more)[0]
    except OSError:
        return 0


class Stream(threading.Thread):
    """A device's open connection."""

    def __init__(self, token, device):
        super().__init__(daemon=True)
        self.connection = http.client.HTTPSConnection("localhost", port, timeout=120, context=trusted())
        self.connection.request("GET", f"/v1/devices/{device}/stream", headers={"Authorization": "Bearer " + token})
        self.answer = self.connection.getresponse()
        assert self.answer.status == 200, self.answer.status
        self.events, self.ended = [], threading.Event()
        self.start()

    def run(self):
        try:
            while line := self.answer.readline():
                if line.startswith(b"data: "):
                    self.events.append(json.loads(line[6:]))
        except (OSError, http.client.HTTPException, ValueError):
            pass
        self.ended.set()


def reload(expect, seconds=20):
    before = logs().count(expect)
    docker("kill", "--signal", "HUP", RUN + "-server")
    until(lambda: logs().count(expect) > before, seconds, "reload: " + expect)


def lose_the_database(identity, config, phone):
    """Copy the running database, go on using it, then lose it and continue with the copy."""
    me, door = identity.sign_in("alex")["access_token"], identity.service_token()

    def publish(text):
        return call("POST", "/v1/notifications", door, {"topic": TOPIC, "payload": {"body": text}}, key=secrets.token_hex(8))[0]
    then = call("GET", "/v1/notifications", me)[1]
    docker("exec", "-u", "postgres", RUN + "-db", "sh", "-ec", "cd /tmp; pg_basebackup -D copy -c fast -X stream; pg_verifybackup -q copy; cp -a copy damaged; printf x >> damaged/global/pg_filenode.map")
    check(docker("exec", "-u", "postgres", RUN + "-db", "pg_verifybackup", "-q", "/tmp/damaged", ok=False).returncode != 0, "the running database can be copied, and a damaged copy is noticed")
    docker("cp", RUN + "-db:/tmp/copy", str(work / "copy"))
    status("POST", "/v1/notifications/delete", me, {"eventIds": [then["events"][0]["eventId"]]})
    assert [publish("Lost one"), publish("Lost two")] == [201, 201]
    phone_at = call("GET", "/v1/notifications", me)[1]["nextCursor"]

    started = time.monotonic()
    docker("stop", "-t", "15", RUN + "-server")
    docker("create", "--name", RUN + "-restored", "--network", f"container:{RUN}-db", "--pids-limit", "256", "--memory", "512m", "--security-opt", "no-new-privileges",
           POSTGRES, "-c", "listen_addresses=127.0.0.1", "-c", "port=5433", "-c", "log_statement=none")
    docker("cp", f"{work / 'copy'}/.", RUN + "-restored:/var/lib/postgresql/data")
    docker("start", RUN + "-restored")

    def restored(sql):
        return docker("exec", "-i", RUN + "-restored", "psql", "-X", "-q", "-At", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-p", "5433", "-d", "notify", feed=sql, ok=False).stdout.strip()
    until(lambda: restored("SELECT 1") == "1", 60, "restored database")
    check(int(restored("SELECT max(last_seq) FROM notify.stream")) < phone_at, "an older copy would reuse alert numbers that the phone has already passed")
    restored((ROOT / "storage/postgres/after-restore.sql").read_text())
    save({**config, "database": {**config["database"], "port": 5433}})
    docker("start", RUN + "-server")
    until(lambda: status("GET", "/health/ready") == 200, 60, "ready on the restored database")
    took = time.monotonic() - started
    now = call("GET", "/v1/notifications", me)[1]
    check([e["eventId"] for e in now["events"]] == [e["eventId"] for e in then["events"]] and status("GET", "/v1/delivery-consents", me) == 200 and status("GET", "/v1/devices", me) == 200,
          f"Notify runs on the restored copy with the same logins and inbox ({took:.0f} s)")
    ahead = Stream(me, phone)
    assert publish("After the restore") == 201
    missed = call("GET", f"/v1/notifications?after={phone_at}", me)[1]["events"]
    until(lambda: ahead.events, 15, "alert after the restore")
    check([e["payload"]["body"] for e in missed] == ["After the restore"] and ahead.events[0]["payload"]["body"] == "After the restore", "a phone that was ahead receives the next alert")


def the_sender(identity):
    """The program that other servers use to send alerts, with the real server and the real sign-in."""
    me = identity.sign_in("alex")["access_token"]
    (work / "sender-secret").write_text(identity.publisher_secret)
    (work / "sender-secret").chmod(0o600)
    (work / "sender.json").write_text(json.dumps({"notify": f"https://localhost:{port}", "issuer": issuer, "clientId": "front-door", "secretFile": str(work / "sender-secret"),
                                                  "rootCertificate": str(etc / "ca.crt"), "waitingFolder": str(work / "sender-waiting")}))

    def tool(*args):
        return subprocess.run([sys.executable, "-I", "-B", str(ROOT / "clients/sender/gc_notify.py"), "--settings", str(work / "sender.json"), *args], capture_output=True, text=True, timeout=120)

    def titles():
        return [e["payload"].get("title") for e in call("GET", "/v1/notifications?limit=100", me)[1]["events"]]
    done = [tool("check"), tool("send", "--topic", TOPIC, "--title", "Sent by the tool", "--level", "warning")]
    check([d.returncode for d in done] == [0, 0] and titles().count("Sent by the tool") == 1, "the sender signs in and its alert is in the inbox")
    done.append(tool("send", "--topic", "alerts/not-granted", "--title", "Not allowed"))
    check(done[-1].returncode == 75 and "may not send to this topic" in done[-1].stderr, "a topic without a grant is reported")
    shutil.rmtree(work / "sender-waiting")
    docker("stop", "-t", "15", RUN + "-server")
    done.append(tool("send", "--topic", TOPIC, "--title", "During the outage"))
    docker("start", RUN + "-server")
    until(lambda: status("GET", "/health/ready") == 200, 60, "ready after the outage")
    done.append(tool("send-waiting"))
    check([d.returncode for d in done[-2:]] == [75, 0] and titles().count("During the outage") == 1, "an alert from an outage arrives once Notify is back")
    check(not any(s in d.stdout + d.stderr for s in sent for d in done), "the sender shows no secret or token")
    # No phone was connected. Without this, these alerts would still be waiting in the next test.
    mine = [e["eventId"] for e in call("GET", "/v1/notifications?limit=100", me)[1]["events"] if "title" in e["payload"]]
    assert call("POST", "/v1/notifications/delete", me, {"eventIds": mine})[1] == {"deleted": 2}


def main():
    docker("build", "-q", "-t", RUN, "-f", str(ROOT / "src/Notify.Server/Containerfile"), str(ROOT))
    user = json.loads(docker("image", "inspect", RUN).stdout)[0]["Config"]["User"]
    check(user == "1654" and docker("run", "--rm", "--network", "none", "--entrypoint", "/bin/sh", RUN, "-c", "true", ok=False).returncode != 0, "image has its own user and no shell")
    openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", "/CN=NotifyServerTest", "-keyout", str(work / "ca.key"), "-out", str(etc / "ca.crt"),
            "-addext", "keyUsage=critical,keyCertSign,cRLSign")
    for name in ("db", "engine", "first", "renewed"):
        certificate(name)
    use_certificate("first")
    docker("network", "create", RUN)
    start_database()
    identity = Identity()
    identity.start()
    identity.set_up()

    # Settings.
    good = settings(identity)
    save(good)
    tried = server("check")
    check(tried.returncode == 0 and "The settings work: 9 grants" in tried.stdout, "good settings pass the check")
    wrong = json.loads(json.dumps(good))
    wrong["grants"][1]["login"] = wrong["grants"][2]["login"]
    outside = json.loads(json.dumps(good))
    outside["grants"][0]["login"] = "../identity.key"
    swapped = json.loads(json.dumps(good))
    swapped["grants"][0]["login"], swapped["workerLogin"] = "worker", "publisher"
    for label, config, expected in (
            ("an unknown setting", {**good, "debug": True}, "'debug'"), ("a repeated setting", json.dumps(good)[:-1] + ',"tenant":"' + TENANT + '"}', "uplicate"), ("a missing setting", {k: v for k, v in good.items() if k != "tenant"}, "tenant"),
            ("one login for two purposes", wrong, "a second time"), ("a login that names another file", outside, "not a usable login name"),
            ("a login with the wrong role", swapped, "RejectedPrincipal"), ("an issuer without HTTPS", {**good, "identity": {**good["identity"], "issuer": issuer.replace("https", "http")}}, "issuer"),
            ("a key and a shared secret", {**good, "identity": {**good["identity"], "secretFile": "/etc/notify/identity.key"}}, "keyFile or secretFile"), ("neither key nor secret", {**good, "identity": {k: v for k, v in good["identity"].items() if k != "keyFile"}}, "keyFile or secretFile"),
            ("an unknown permission", {**good, "grants": [{**good["grants"][0], "permission": "notify.everything"}]}, "permission is unknown"), ("no grants", {**good, "grants": []}, "grants"), ("a public address with a slash at the end", {**good, "publicAddress": good["publicAddress"] + "/"}, "publicAddress"), ("a public address without HTTPS", {**good, "publicAddress": "http://localhost"}, "publicAddress")):
        save(config)
        tried = server("check")
        check(tried.returncode == 1 and expected in tried.stdout + tried.stderr and not any(s in tried.stdout + tried.stderr for s in sent), f"{label} is refused with a clear reason")
    save(good)
    (etc / "identity.key").chmod(0o640)
    tried = server("check")
    check(tried.returncode == 1 and "only the server's account can read" in tried.stdout + tried.stderr and not any(s in tried.stdout + tried.stderr for s in sent), "a key that others can read is refused")
    (etc / "identity.key").chmod(0o600)
    right = (etc / "passwords/worker").read_text()
    (etc / "passwords/worker").write_text("wrong\n")
    tried = server("check")
    check(tried.returncode == 1 and "login 'worker' cannot be used" in tried.stdout and right.strip() not in tried.stdout, "a wrong database password is named as such")
    (etc / "passwords/worker").write_text(right)
    check(server("start").returncode == 2, "an unknown command explains the usage")

    # Start before Identity answers, with variables that must not matter.
    docker("pause", RUN + "-identity")
    docker("run", "-d", "--name", RUN + "-server", *HARDENED, "-e", "ASPNETCORE_URLS=http://0.0.0.0:18999", "-e", "Logging__LogLevel__Default=Trace",
           "-e", "Logging__LogLevel__Microsoft.AspNetCore.Hosting.Diagnostics=Information", RUN)
    until(lambda: "Waiting for Identity" in logs(), 30, "waiting message")
    check(status("GET", "/health/live") == 0, "nothing is offered while Identity is missing")
    docker("unpause", RUN + "-identity")
    until(lambda: status("GET", "/health/ready") == 200, 60, "ready")
    check("Notify is running with 9 grants" in logs(), "starts by itself once Identity answers")
    check(docker("exec", RUN + "-server", "dotnet", "/app/Notify.Server.dll", "health", "/etc/notify/config.json", ok=False).returncode == 0, "health command agrees")

    # The front door of the server.
    context = trusted()
    context.set_alpn_protocols(["h2", "http/1.1"])
    with socket.create_connection(("localhost", port), 5) as raw, context.wrap_socket(raw, server_hostname="localhost") as secure:
        check(secure.version() == "TLSv1.3" and secure.selected_alpn_protocol() == "h2", "offers TLS 1.3 and HTTP/2")
    with socket.create_connection(("localhost", port), 5) as raw:
        raw.sendall(b"GET /health/live HTTP/1.1\r\nHost: localhost\r\n\r\n")
        raw.settimeout(5)
        try:
            plain = raw.recv(100)
        except OSError:
            plain = b""
        check(not plain.startswith(b"HTTP"), "answers nothing without TLS")
    code, body, headers = call("GET", "/health/live")
    check((code, body) == (200, {"status": "live"}) and "Server" not in headers, "health answer says one word and names no software")
    check(status("GET", "/v1/notifications") == 401 and status("GET", "/v1/notifications", "x" * 60) == 401 and status("GET", "/") == 404, "nothing else is open without sign-in")

    code, body, _ = call("GET", "/.well-known/oauth-protected-resource")
    check(code == 200 and body["resource"] == f"https://localhost:{port}" and body["authorization_servers"] == [issuer] and set(body["scopes_supported"]) == {PUBLISH, READ, DELETE, CONSENT, DEVICES}, "an app learns where people sign in")

    # The whole way of an alert.
    alex, blair, door = identity.sign_in("alex"), identity.sign_in("blair"), identity.service_token()
    me, other = alex["access_token"], blair["access_token"]
    phone, tablet = str(uuid.uuid4()), str(uuid.uuid4())
    check(status("PUT", f"/v1/devices/{phone}", me, {"name": "Phone"}) == 201 and status("PUT", f"/v1/devices/{tablet}", other, {"name": "Tablet"}) == 201, "two people register a device")
    mine, theirs = Stream(me, phone), Stream(other, tablet)

    def publish(text, token=door):
        return status("POST", "/v1/notifications", token, {"topic": TOPIC, "payload": {"body": text}}, key=secrets.token_hex(8))
    check(publish(CONTENT + " before") == 201, "service publishes")
    listed = call("GET", "/v1/delivery-consents", me)[1]
    check(len(json.dumps(listed)) > 20 and status("PUT", "/v1/delivery-consents", me, {"publisher": PUBLISHER, "topic": TOPIC, "enabled": True}) == 200, "person allows this source")
    check(publish(CONTENT) == 201, "service publishes again")
    until(lambda: mine.events, 15, "alert on the phone")
    alert = mine.events[0]
    check(alert["payload"]["body"] == CONTENT and alert["publisher"]["name"] == "Front door" and len(mine.events) == 1, "the phone receives only the alert that was allowed")
    code, body, _ = call("POST", f"/v1/devices/{phone}/confirmations", me, {"eventId": alert["eventId"], "generation": alert["generation"]})
    check((code, body) == (200, {"confirmed": True}), "the phone confirms it")
    until(lambda: psql("SELECT count(*) FROM notify.outbox WHERE state='dispatched'") == "1", 10, "recorded delivery")
    check(len(call("GET", "/v1/notifications", me)[1]["events"]) == 2, "both alerts are in the inbox")
    check(not theirs.events and call("GET", "/v1/notifications", other)[1]["events"] == [], "the other person sees nothing")
    check(publish("x", me) == 403 and status("GET", "/v1/notifications", door) == 403, "people cannot publish and services cannot read")

    # Changes while running.
    fewer = {**good, "grants": [g for g in good["grants"] if g["login"] != "blair_devices"]}
    save(fewer)
    reload("Reloaded: 8 grants, 0 new")
    check(theirs.ended.wait(5) and status("GET", "/v1/devices", other) == 403, "a removed permission ends the stream and refuses the person")
    check(not mine.ended.is_set() and status("GET", "/v1/notifications", other) == 200, "everyone and everything else goes on")
    for label, config, reason in (("a broken file", "{", "not valid"), ("another tenant", {**fewer, "tenant": str(uuid.uuid4())}, "Restart it"), ("a grant without a password", {**fewer, "grants": [*fewer["grants"], {**good["grants"][0], "subject": "someone", "login": "nobody"}]}, "'nobody'")):
        save(config)
        reload(reason)
        check(status("GET", "/v1/notifications", me) == 200 and not mine.ended.is_set(), f"{label} is refused and changes nothing")
    save(fewer)
    for login in ("alex_read", "worker"):
        psql(f"SET password_encryption='scram-sha-256'; ALTER ROLE {login} PASSWORD '{password(login)}';")
    use_certificate("renewed")
    reload("Reloaded: 8 grants, 1 new")
    with socket.create_connection(("localhost", port), 5) as raw, context.wrap_socket(raw, server_hostname="localhost") as secure:
        check(dict(x[0] for x in secure.getpeercert()["subject"])["commonName"] == "renewed", "a renewed certificate is used at once")
    psql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename IN ('alex_read','worker')")
    time.sleep(3)
    check(status("GET", "/v1/notifications", me) in (200, 503), "a dropped database connection is a reason to try again, not an error")
    until(lambda: status("GET", "/v1/notifications", me) == 200, 10, "inbox with the new password")
    check(True, "new database passwords work")
    check(not mine.ended.is_set() and publish(CONTENT + " after") == 201, "the phone stayed connected through all of it")
    until(lambda: len(mine.events) == 2, 15, "alert after the changes")
    check(mine.events[1]["payload"]["body"] == CONTENT + " after", "alerts still arrive after the changes")
    call("POST", f"/v1/devices/{phone}/confirmations", me, {"eventId": mine.events[1]["eventId"], "generation": mine.events[1]["generation"]})

    # A quiet night. The clock is the server's own, so the period is set around this moment.
    def clock(minutes):
        return time.strftime("%H:%M", time.gmtime(time.time() + 60 * minutes))
    before_night = len(mine.events)
    code, body, _ = call("PUT", "/v1/quiet-hours", me, {"enabled": True, "start": clock(-60), "end": clock(60), "timeZone": "Etc/UTC"})
    check(code == 200 and body["quietNow"] and publish(CONTENT + " at night") == 201, "a person sets quiet hours, and an alert is published")
    time.sleep(6)  # Three times the pause between two looks at the database.
    check(len(mine.events) == before_night and call("GET", "/v1/notifications", me)[1]["events"][-1]["payload"]["body"] == CONTENT + " at night", "the phone stays quiet, and the alert is in the inbox")
    code, body, _ = call("POST", "/v1/devices/test-alert", me)
    until(lambda: len(mine.events) == before_night + 1, 15, "test alert during the night")
    alert = mine.events[-1]
    check(code == 201 and alert["eventId"] == body["eventId"] and alert["publisher"]["name"] == "Notify" and alert["payload"]["title"] == "Test alert", "a test alert comes at once, also in quiet hours")
    check(call("POST", "/v1/devices/test-alert", me)[:2] == (200, {**body, "created": False}) and status("POST", "/v1/devices/test-alert", door) == 403 and status("POST", "/v1/devices/test-alert", me, {"body": "x"}) == 400,
          "asking twice sends one, services may not ask, and nobody can add words")
    confirmed = call("POST", f"/v1/devices/{phone}/confirmations", me, {"eventId": alert["eventId"], "generation": alert["generation"]})
    check(confirmed[1] == {"confirmed": True} and call("POST", "/v1/notifications/delete", me, {"eventIds": [alert["eventId"]]})[1] == {"deleted": 1}, "it is confirmed and deleted like any other alert")
    check(status("PUT", "/v1/quiet-hours", me, {"enabled": False}) == 200, "quiet hours end")
    until(lambda: len(mine.events) == before_night + 2, 15, "alert after the night")
    check(mine.events[-1]["payload"]["body"] == CONTENT + " at night", "the alert that waited arrives")
    call("POST", f"/v1/devices/{phone}/confirmations", me, {"eventId": mine.events[-1]["eventId"], "generation": mine.events[-1]["generation"]})
    until(lambda: psql("SELECT count(*) FROM notify.outbox WHERE state='dispatched'") == "3", 10, "recorded deliveries")

    # Things that go wrong.
    psql("UPDATE notify_access.worker_grant SET active=false WHERE role_name='worker'")
    psql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename='worker'")
    until(lambda: "Alert delivery stopped (Denied)" in logs(), 80, "worker refused")
    until(lambda: status("GET", "/health/ready") == 503, 10, "not ready without the worker")
    check(status("GET", "/health/live") == 200 and status("GET", "/v1/notifications", me) == 200, "a stopped worker is reported and the inbox still works")
    psql("UPDATE notify_access.worker_grant SET active=true WHERE role_name='worker'")
    until(lambda: status("GET", "/health/ready") == 200, 40, "ready again")
    check(True, "the worker returns by itself")
    docker("pause", RUN + "-identity")
    started = time.monotonic()
    check(status("GET", "/v1/notifications", me) == 503 and time.monotonic() - started < 12, "calls are refused while Identity is down")
    docker("unpause", RUN + "-identity")
    until(lambda: status("GET", "/v1/notifications", me) == 200, 30, "Identity back")
    identity.sign_out(alex)
    check(status("GET", "/v1/notifications", me) == 401, "a sign-out counts at once")
    docker("pause", RUN + "-db")
    until(lambda: status("GET", "/health/ready") == 503, 20, "not ready without the database")
    check(status("GET", "/health/live") == 200, "a missing database is reported")
    docker("unpause", RUN + "-db")
    until(lambda: status("GET", "/health/ready") == 200, 40, "database back")

    # Stop.
    me = identity.sign_in("alex")["access_token"]
    mine = Stream(me, phone)
    started = time.monotonic()
    docker("stop", "-t", "15", RUN + "-server")
    took, state = time.monotonic() - started, json.loads(docker("inspect", RUN + "-server").stdout)[0]["State"]
    check(state["ExitCode"] == 0 and took < 9 and mine.ended.wait(5) and "Notify has stopped" in logs(), f"stops cleanly with a phone connected ({took:.1f} s)")
    due = "SELECT count(*) FROM notify.outbox WHERE state='dispatched'"
    psql("UPDATE notify.outbox SET finished_at=clock_timestamp()-interval '31 days' WHERE state='dispatched'")
    docker("start", RUN + "-server")
    until(lambda: status("GET", "/health/ready") == 200, 60, "ready after a restart")
    check(len(call("GET", "/v1/notifications", me)[1]["events"]) == 4, "the inbox is complete after a restart")
    written = logs()
    check("retention period: 3 delivered" in written and "Housekeeping: removed" not in written and psql(due) == "3", "housekeeping counts and removes nothing unless told to")
    save({**fewer, "maintenance": {**good["maintenance"], "removeDueRecords": True}})
    docker("restart", "-t", "15", RUN + "-server")
    until(lambda: "Housekeeping: removed 3 records" in logs() and status("GET", "/health/ready") == 200, 60, "removal")
    check(psql(due) == "0" and len(call("GET", "/v1/notifications", me)[1]["events"]) == 4, "told to, it removes only the due records and never the inbox")
    written = logs()
    check(not any(s in written for s in sent) and CONTENT not in written and "/v1/" not in written and not any(s in written for s in identity.subjects.values()),
          "the log holds no token, secret, alert, address or person")
    check(all(" GoreeCloud.Notify." in line for line in written.splitlines()) and written.count("Access token refused: format") == 1, "the log holds only Notify's own lines, one for each refusal")
    the_sender(identity)
    lose_the_database(identity, fewer, phone)
    print(f"SERVER_TEST_PASSED {checks} checks", flush=True)


try:
    main()
except BaseException:
    print("--- server log ---\n" + logs()[-6000:], file=sys.stderr)
    raise
finally:
    for name in ("server", "identity", "restored", "db"):
        docker("rm", "-fv", f"{RUN}-{name}", ok=False)
    docker("network", "rm", RUN, ok=False)
    docker("rmi", "-f", RUN, ok=False)
    shutil.rmtree(work, ignore_errors=True)
