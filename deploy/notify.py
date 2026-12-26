#!/usr/bin/env python3
"""Install Notify for a family on one server, connect it to GoreeCloud Identity, and look after it.

Everything lives in one private folder. Outside it are only two containers, their networks, one local image
and the backups. No port is published. See README.md.
"""
import argparse
import base64
from contextlib import contextmanager
import fcntl
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import time
import urllib.parse
import uuid

SOURCE = Path(__file__).resolve().parent
# Another name keeps a rehearsal apart from the real installation.
PROJECT = os.environ.get("NOTIFY_INSTANCE", "goreecloud-notify")
if not re.fullmatch(r"goreecloud-[a-z][a-z0-9-]{2,40}", PROJECT):
    sys.exit("notify: NOTIFY_INSTANCE is not a usable name")
SHARE = Path.home() / ".local/share/goreecloud"
HOME, BACKUPS = SHARE / PROJECT.removeprefix("goreecloud-"), SHARE / (PROJECT.removeprefix("goreecloud-") + "-backups")
IDENTITY = Path(os.environ.get("NOTIFY_IDENTITY_HOME", SHARE / "identity"))
IMAGE, PREVIOUS, INGRESS, OUTGOING = PROJECT + ":local", PROJECT + ":previous", PROJECT + "-ingress", PROJECT + "-outgoing"
APP, CALLBACK = "notify-android", "com.goreecloud.notify:/signed-in"
PUBLISH = "notify.events.publish"
PERSON_MAY = {"read": "notify.inbox.read", "delete": "notify.inbox.delete", "consent": "notify.consents.manage", "devices": "notify.devices.use"}
COLUMN = {"read": "", "delete": ",delete_events", "consent": ",manage_consent", "devices": ",use_devices"}
KEEP_BACKUPS, YEARS = 14, 10
HOST = re.compile(r"(?=.{4,253}\Z)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]*[a-z0-9]\Z")
ACCOUNT = re.compile(r"[a-z][a-z0-9-]{2,63}\Z")
TOPIC = re.compile(r"[a-z0-9][a-z0-9_-]{0,63}(/[a-z0-9][a-z0-9_-]{0,63}){0,7}\Z")


def fail(message):
    sys.exit("notify: " + message)


def state(*parts):
    return HOME.joinpath("state", *parts)


def run(*args, check=True, **kwargs):
    done = subprocess.run([str(a) for a in args], capture_output=True, timeout=kwargs.pop("timeout", 300), **{"text": True, **kwargs})
    if check and done.returncode:
        # Commands that handle secrets do not print them.
        said = done.stderr or done.stdout
        fail(f"{Path(str(args[0])).name} {args[1] if len(args) > 1 else ''} failed: {(said if isinstance(said, str) else said.decode(errors='replace'))[-700:]}")
    return done.stdout


def private(path, text):
    """Write a file that only this account can read, completely or not at all."""
    path = Path(path)
    part = path.with_name(path.name + ".part")
    with open(os.open(part, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as file:
        file.write(text)
        file.flush()
        os.fsync(file.fileno())
    part.replace(path)


def load(*parts):
    if not state(*parts).exists():
        fail("not installed")
    return json.loads(state(*parts).read_text(encoding="utf-8"))


@contextmanager
def alone():
    with open(os.open(state("lock"), os.O_WRONLY | os.O_CREAT, 0o600), "w") as file:
        fcntl.flock(file, fcntl.LOCK_EX)
        yield


def compose(*args, **kwargs):
    env = {**os.environ, "NOTIFY_UID": str(os.getuid()), "NOTIFY_GID": str(os.getgid()), "NOTIFY_STATE": str(state()), "NOTIFY_IMAGE": IMAGE,
           "NOTIFY_ALIAS": PROJECT, "NOTIFY_INGRESS": INGRESS, "NOTIFY_IDENTITY_NETWORK": load("settings.json")["identity_network"]}
    return run("docker", "compose", "-p", PROJECT, "-f", HOME / "compose.yaml", *args, env=env, timeout=900, **kwargs)


def container(part):
    return f"{PROJECT}-{part}-1"


def networks():
    return set(run("docker", "network", "ls", "--format", "{{.Name}}").split())


def sql(text):
    return run("docker", "exec", "-i", container("database"), "psql", "-X", "-q", "-At", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "notify", input=text).strip()


def health(part):
    return run("docker", "inspect", "-f", "{{.State.Status}} {{.State.Health.Status}}", container(part), check=False).strip()


# --- Install ------------------------------------------------------------------

def certificates(host_names):
    """This installation's own authority. Its key is deleted at once, so nobody can make another certificate with it."""
    with_key = ("openssl", "req", "-newkey", "rsa:3072", "-nodes", "-subj")
    run(*with_key, "/CN=" + PROJECT, "-x509", "-days", 365 * YEARS, "-addext", "keyUsage=critical,keyCertSign,cRLSign", "-keyout", state("ca.key"), "-out", state("ca.crt"))
    try:
        for folder, name in host_names:
            run(*with_key, "/CN=" + name, "-keyout", state(folder, "tls.key"), "-out", state("request"))
            private(state("extra"), f"subjectAltName=DNS:{name}\nextendedKeyUsage=serverAuth\nbasicConstraints=critical,CA:false\nkeyUsage=critical,digitalSignature,keyEncipherment\n"
                                    "subjectKeyIdentifier=hash\nauthorityKeyIdentifier=keyid\n")
            run("openssl", "x509", "-req", "-in", state("request"), "-CA", state("ca.crt"), "-CAkey", state("ca.key"), "-CAcreateserial", "-days", 365 * YEARS, "-extfile", state("extra"),
                "-out", state(folder, "tls.crt"))
            state(folder, "tls.key").chmod(0o600)
    finally:
        for name in ("ca.key", "ca.srl", "request", "extra"):
            state(name).unlink(missing_ok=True)
    shutil.copyfile(state("ca.crt"), state("server/ca.crt"))


def public_key(path):
    """The public half, in the form that Identity registers. The ID follows from the key (RFC 7638)."""
    point = run("openssl", "pkey", "-in", path, "-pubout", "-outform", "DER", text=False)[-64:]

    def text(data):
        return base64.urlsafe_b64encode(data).decode().rstrip("=")
    named = {"crv": "P-256", "kty": "EC", "x": text(point[:32]), "y": text(point[32:])}
    return {**named, "kid": text(hashlib.sha256(json.dumps(named, separators=(",", ":"), sort_keys=True).encode()).digest()), "alg": "ES256", "use": "sig"}


def migrations(folder):
    """Database changes by name. Those in the installation's own folder were already applied."""
    return {path.name: path.read_text(encoding="utf-8") for path in sorted(folder.glob("[0-9]*.sql"))}


def revision():
    return run("git", "-C", SOURCE, "rev-parse", "HEAD", check=False).strip() or "unknown"


def build():
    run("docker", "build", "--quiet", "--tag", IMAGE, "--file", SOURCE.parent / "src/Notify.Server/Containerfile", SOURCE.parent, timeout=1200)


def new_login(login, group):
    word = secrets.token_urlsafe(36)
    sql(f"SET password_encryption='scram-sha-256'; CREATE ROLE {login} LOGIN PASSWORD '{word}' IN ROLE {group};")
    private(state("server/passwords", login), word + "\n")


def install(args):
    if HOME.exists():
        fail(f"{HOME} already exists")
    if run("docker", "ps", "-aq", "--filter", f"label=com.docker.compose.project={PROJECT}").strip():
        fail("containers of an earlier installation still exist")
    issuer = urllib.parse.urlsplit(args.issuer)
    if not HOST.fullmatch(args.host) or issuer.scheme != "https" or not HOST.fullmatch(issuer.netloc) or not re.fullmatch(r"/realms/[a-z][a-z0-9-]*", issuer.path) or issuer.query or issuer.fragment:
        fail("name the host only, such as notify.example.org, and Identity's issuer, such as https://identity.example.org/realms/family")
    if args.identity_network and args.identity_network not in networks():
        fail("that network does not exist")
    if INGRESS in networks() or OUTGOING in networks():
        fail("a network of an earlier installation still exists")
    os.umask(0o077)
    for name in ("", "storage", "state", "state/database", "state/database-secrets", "state/server", "state/server/passwords"):
        (HOME / name).mkdir(parents=True, mode=0o700)
    for name in ("notify.py", "compose.yaml", "notify.caddy"):
        shutil.copyfile(SOURCE / name, HOME / name)
    for path in (SOURCE.parent / "storage/postgres").glob("*.sql"):
        shutil.copyfile(path, HOME / "storage" / path.name)
    private(state("settings.json"), json.dumps({"host": args.host, "issuer": args.issuer, "identity_network": args.identity_network or OUTGOING, "tenant": str(uuid.uuid4()),
                                               "revision": revision()}, indent=2))
    private(state("people.json"), "{}")
    private(state("senders.json"), "{}")
    build()
    certificates((("server", PROJECT), ("database-secrets", "database")))
    run("openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256", "-out", state("server/identity.key"))
    state("server/identity.key").chmod(0o600)
    private(state("database-secrets/password"), secrets.token_urlsafe(36))
    private(state("database-secrets/pg_hba.conf"), "local all postgres trust\nlocal replication postgres trust\nhostssl notify all all scram-sha-256\nhostnossl all all all reject\n")
    ca = base64.b64encode(run("openssl", "x509", "-in", state("ca.crt"), "-outform", "DER", text=False)).decode()
    private(HOME / "notify.caddy", (SOURCE / "notify.caddy").read_text(encoding="utf-8").replace("@HOST@", args.host).replace("@ALIAS@", PROJECT).replace("@CA@", ca))
    # Only the web server and Notify share this one. It cannot reach the internet.
    run("docker", "network", "create", "--internal", "--label", "owner=" + PROJECT, INGRESS)
    if not args.identity_network:
        run("docker", "network", "create", "--label", "owner=" + PROJECT, OUTGOING)
    compose("pull", "--quiet", "database")
    compose("up", "--detach", "--wait", "database")
    for text in migrations(HOME / "storage").values():
        sql(text)
    for login in ("worker", "housekeeper"):
        new_login(login, "notify_worker")
        sql(f"INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active,purge) SELECT oid,rolname,'{load('settings.json')['tenant']}',true,{str(login == 'housekeeper').lower()} "
            f"FROM pg_roles WHERE rolname='{login}';")
    private(state("ready"), "")
    print(f"Installed. Only the database runs. Next: register, add-person, start. All further commands use {HOME / 'notify.py'}")


# --- Identity -----------------------------------------------------------------

def identity():
    """Identity's own tool on this machine, unchanged."""
    path = IDENTITY / "identity.py"
    if not path.is_file():
        fail("GoreeCloud Identity is not installed on this machine")
    spec = importlib.util.spec_from_file_location("identity", path)
    module = importlib.util.module_from_spec(spec)
    sys.dont_write_bytecode = True
    spec.loader.exec_module(module)
    if load("settings.json")["issuer"] != f"https://{module.settings()['host']}/realms/{module.SPACE}":
        fail("this Notify belongs to another Identity")
    module.library()
    return module


def records():
    """Everything that Identity should know about Notify, made with Identity's own generator."""
    from service_access import build_api, build_person_client, build_scope, build_service_client
    scopes = [build_scope(scope) for scope in (PUBLISH, *PERSON_MAY.values())]
    # The generator accepts web and loopback addresses only. Neither fits a phone app that works with
    # anyone's server, so its own address scheme (RFC 8252, section 7.1) and lasting sign-in are added here.
    app = build_person_client(APP, "native", "http://127.0.0.1:1/unused", list(PERSON_MAY.values()), account_name=True)
    app["redirectUris"] = [CALLBACK]
    app["optionalClientScopes"].append("offline_access")
    clients = [{**build_api("notify", public_keys={"keys": [public_key(state("server/identity.key"))]}), "enabled": True}, {**app, "name": "GoreeCloud Notify", "enabled": True}]
    for name, sender in load("senders.json").items():
        secret = {} if sender.get("removed") else {"secret": state("sender-secrets", name).read_text().strip()}
        clients.append({**build_service_client(name, [PUBLISH]), "name": sender["title"], **secret, "enabled": not sender.get("removed")})
    return scopes, clients


def register(_=None):
    """Tell Identity about Notify, its app and its senders. Repeating it repairs what differs. Restarts Identity once."""
    with alone():
        module = identity()
        from service_access import CALLER_NETWORK_CLAIMS
        scopes, clients = records()
        at = "/" + module.SPACE
        print("Identity restarts now. Nobody can sign in for about a minute.")
        with module.full_access() as admin:
            # The engine would otherwise write a sender's host name and address into its tokens.
            for scope in json.loads(admin(at + "/client-scopes")):
                for mapper in scope.get("protocolMappers", []) if scope["name"] == "service_account" else []:
                    if mapper["config"].get("claim.name") in CALLER_NETWORK_CLAIMS:
                        admin(f"{at}/client-scopes/{scope['id']}/protocol-mappers/models/{mapper['id']}", method="DELETE", expected=(204,))

            def put(client):
                """Create one client, or change it without giving its account or people's sign-ins a new number."""
                name = client["clientId"]
                old = json.loads(admin(f"{at}/clients?clientId={name}"))
                if not old:
                    return admin(at + "/clients", payload=client, expected=(201,))
                where = f"{at}/clients/{old[0]['id']}"
                admin(where, method="PUT", payload={k: v for k, v in client.items() if k not in ("protocolMappers", "defaultClientScopes", "optionalClientScopes")}, expected=(204,))
                for mapper in json.loads(admin(where)).get("protocolMappers", []):
                    admin(f"{where}/protocol-mappers/models/{mapper['id']}", method="DELETE", expected=(204,))
                for mapper in client.get("protocolMappers", []):
                    admin(where + "/protocol-mappers/models", payload=mapper, expected=(201,))
                for kind in ("default", "optional"):
                    has, wants = {s["name"]: s["id"] for s in json.loads(admin(f"{where}/{kind}-client-scopes"))}, set(client[kind + "ClientScopes"])
                    # The engine adds its own scope for service accounts.
                    for scope in set(has) - wants - {"service_account"}:
                        admin(f"{where}/{kind}-client-scopes/{has[scope]}", method="DELETE", expected=(204,))
                    for scope in wants - set(has):
                        admin(f"{where}/{kind}-client-scopes/{numbers[scope]}", method="PUT", expected=(204,))

            numbers = {scope["name"]: scope["id"] for scope in json.loads(admin(at + "/client-scopes"))}
            mine = [client["clientId"] for client in clients]
            put(clients[0])
            for scope in scopes:
                if scope["name"] not in numbers:
                    admin(at + "/client-scopes", payload=scope, expected=(201,))
            numbers = {scope["name"]: scope["id"] for scope in json.loads(admin(at + "/client-scopes"))}
            for client in clients[1:]:
                put(client)
            found = {client["clientId"]: client for client in json.loads(admin(at + "/clients")) if client["clientId"] in mine}
            subjects = {name: json.loads(admin(f"{at}/clients/{found[name]['id']}/service-account-user"))["id"] for name in load("senders.json")}
        differences = [f"{client['clientId']}: {key}" for client in clients for key in ("enabled", "publicClient", "redirectUris", "serviceAccountsEnabled", "standardFlowEnabled",
                       "directAccessGrantsEnabled", "implicitFlowEnabled", "fullScopeAllowed", "clientAuthenticatorType") if key in client and found[client["clientId"]].get(key) != client[key]]
        if differences:
            fail("Identity did not take everything over: " + ", ".join(differences))
        senders = load("senders.json")
        for name, subject in subjects.items():
            senders[name]["subject"] = subject
        private(state("senders.json"), json.dumps(senders, indent=2))
        private(state("registered"), time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()))
        apply()
    print("Identity knows: " + ", ".join(sorted(mine)))


# --- People and senders -------------------------------------------------------

def apply():
    """Write the settings from the people and senders, and let a running Notify take them over."""
    base, people, senders = load("settings.json"), load("people.json"), load("senders.json")
    grants = [{"subject": person["subject"], "permission": permission, "recipient": person["inbox"], "login": f"{person['login']}_{kind}"} for person in people.values() for kind, permission in PERSON_MAY.items()]
    senders = {name: sender for name, sender in senders.items() if "subject" in sender and not sender.get("removed")}
    grants += [{"subject": sender["subject"], "permission": PUBLISH, "recipient": people[sender["person"]]["inbox"], "login": sender["login"]} for sender in senders.values()]
    trust = {"rootCertificate": "/etc/notify/identity-ca.crt"} if state("server/identity-ca.crt").exists() else {}
    private(state("server/config.json"), json.dumps({
        "publicAddress": "https://" + base["host"],
        "listen": {"address": "0.0.0.0", "port": 8443, "certificate": "/etc/notify/tls.crt", "key": "/etc/notify/tls.key"},
        "identity": {"issuer": base["issuer"], "keyFile": "/etc/notify/identity.key", "callers": {APP: "person", **{name: "service" for name in senders}}, **trust},
        "database": {"host": "database", "port": 5432, "name": "notify", "rootCertificate": "/etc/notify/ca.crt", "passwordDirectory": "/etc/notify/passwords"},
        "tenant": base["tenant"], "workerLogin": "worker", "grants": grants,
        "maintenance": {"login": "housekeeper", "everyHours": 24, "expireHeldAfterDays": 30}}, indent=2))


def free_login(letter):
    """Numbers instead of names, so that database logs and backups name nobody. Never used twice."""
    used = set(sql("SELECT rolname FROM pg_roles").split())
    return next(f"{letter}{n}" for n in range(1, 10000) if not any(u == f"{letter}{n}" or u.startswith(f"{letter}{n}_") for u in used))


def close(login, table):
    """End a database login for good. The entry stays, so that its number is not used again."""
    sql(f"BEGIN; UPDATE notify_access.{table} SET active=false WHERE role_name='{login}'; ALTER ROLE {login} NOLOGIN PASSWORD NULL; COMMIT;\n"
        f"SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE usename='{login}';")
    state("server/passwords", login).unlink(missing_ok=True)


def restart_if_running():
    """Takes over new people and senders at once. Phones reconnect by themselves."""
    if health("server").startswith("running"):
        compose("restart", "server")


def add_person(args):
    if not ACCOUNT.fullmatch(args.name):
        fail("use the account name at Identity")
    with alone():
        people = load("people.json")
        if args.name in people:
            fail("that person is already there")
        module = identity()
        found = module.named(module.operator(), args.name)
        if not found:
            fail("Identity has no account with that name")
        login, inbox, tenant = free_login("p"), str(uuid.uuid4()), load("settings.json")["tenant"]
        for kind in PERSON_MAY:
            new_login(f"{login}_{kind}", "notify_recipient")
            sql(f"INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active{COLUMN[kind]}) SELECT oid,rolname,'{tenant}','{inbox}',true{',true' if COLUMN[kind] else ''} "
                f"FROM pg_roles WHERE rolname='{login}_{kind}';")
        people[args.name] = {"subject": found[0]["id"], "login": login, "inbox": inbox}
        private(state("people.json"), json.dumps(people, indent=2))
        apply()
        restart_if_running()
    print(f"{args.name} can use Notify now, with their own inbox.")


def remove_person(args):
    with alone():
        people = load("people.json")
        if args.name not in people:
            fail("that person does not use Notify")
        if any(s["person"] == args.name and not s.get("removed") for s in load("senders.json").values()):
            fail("first remove the senders that write to this person")
        person = people.pop(args.name)
        private(state("people.json"), json.dumps(people, indent=2))
        for kind in PERSON_MAY:
            close(f"{person['login']}_{kind}", "read_grant")
        if people:
            apply()
            restart_if_running()
        elif health("server").startswith("running"):
            compose("stop", "server")
    print(f"{args.name} can no longer use Notify. The inbox stays in the database, and nobody can open it. The account at Identity is unchanged.")


def add_sender(args):
    topics, title = sorted(set(args.topic)), args.title.strip()
    if not ACCOUNT.fullmatch(args.id) or args.id.endswith("-api") or args.id == APP or not all(TOPIC.fullmatch(t) for t in topics):
        fail("an ID has 3 to 64 lowercase letters, digits or hyphens. Topics look like servers/backup")
    if not 1 <= len(title) <= 60 or not title.isprintable() or set(title) & set("<>&$'\"\\"):
        fail("give a short name that people recognize, without quotation marks")
    with alone():
        people, senders, tenant = load("people.json"), load("senders.json"), load("settings.json")["tenant"]
        if args.id in senders or args.to not in people:
            fail("that sender is or was already there, or the person does not use Notify")
        module = identity()
        if module.operator().get("/clients?clientId=" + args.id):
            fail("Identity already uses that ID for something else")
        login, publisher = free_login("s"), str(uuid.uuid4())
        new_login(login, "notify_publisher")
        sql(f"INSERT INTO notify_access.publisher_profile VALUES('{tenant}','{publisher}','{title}');")
        for topic in topics:
            sql("INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent) "
                f"SELECT oid,rolname,'{tenant}','{people[args.to]['inbox']}','{topic}','{publisher}',true,true FROM pg_roles WHERE rolname='{login}';")
        state("sender-secrets").mkdir(mode=0o700, exist_ok=True)
        private(state("sender-secrets", args.id), secrets.token_urlsafe(36) + "\n")
        senders[args.id] = {"title": title, "login": login, "topics": topics, "person": args.to}
        private(state("senders.json"), json.dumps(senders, indent=2))
    register()
    restart_if_running()
    print(f"{title} may send to {args.to} now. The alerts reach the phone only after {args.to} turned them on in the app. Its secret: {state('sender-secrets', args.id)}")


def remove_sender(args):
    with alone():
        senders = load("senders.json")
        if args.id not in senders or senders[args.id].get("removed"):
            fail("there is no such sender")
        senders[args.id]["removed"] = True
        private(state("senders.json"), json.dumps(senders, indent=2))
        close(senders[args.id]["login"], "publish_grant")
        state("sender-secrets", args.id).unlink(missing_ok=True)
        apply()
        restart_if_running()
    print("Notify refuses this sender from now on. Its old alerts stay. The next register also turns it off at Identity.")


# --- Everyday -----------------------------------------------------------------

def start(_=None):
    if not state("ready").exists() or not state("registered").exists() or not load("people.json"):
        fail("first run install, register and add-person")
    apply()
    compose("up", "--detach", "--no-build")
    print("Started. Notify waits for Identity and then runs. See: check")


def stop(_=None):
    compose("stop")
    print("Stopped. Nothing is lost.")


def update(_=None):
    """Bring a running installation to the source next to this file. If the new version does not start, the old one returns."""
    if SOURCE == HOME:
        fail("run this from the new source, not from the installation")
    if not state("ready").exists():
        fail("not installed")
    for part in ("database", "server"):
        if health(part) != "running healthy":
            fail(f"first repair what is there: the {part} is {health(part) or 'missing'}")
    applied, wanted = migrations(HOME / "storage"), migrations(SOURCE.parent / "storage/postgres")
    for name, text in applied.items():
        if wanted.get(name) != text:
            fail(f"{name} is missing or different in this source, so it does not belong to this installation or is older")
    backup()
    with alone():
        names = ("notify.py", "compose.yaml")
        before = {name: (HOME / name).read_text(encoding="utf-8") for name in names}
        oldest = run("docker", "image", "inspect", "-f", "{{.Id}}", PREVIOUS, check=False).strip()
        run("docker", "tag", IMAGE, PREVIOUS)
        try:
            build()
            # Each one is applied completely or not at all, and leaves the old version working.
            for name in sorted(wanted.keys() - applied.keys()):
                sql(wanted[name])
                private(HOME / "storage" / name, wanted[name])
            private(HOME / "storage/after-restore.sql", (SOURCE.parent / "storage/postgres/after-restore.sql").read_text(encoding="utf-8"))
            for name in names:
                private(HOME / name, (SOURCE / name).read_text(encoding="utf-8"))
            compose("up", "--detach", "--no-build", "--wait", "--wait-timeout", "180")
        except BaseException as problem:
            failed = run("docker", "image", "inspect", "-f", "{{.Id}}", IMAGE).strip()
            run("docker", "tag", PREVIOUS, IMAGE)
            for name in names:
                private(HOME / name, before[name])
            compose("up", "--detach", "--no-build", "--wait", "--wait-timeout", "180")
            run("docker", "image", "rm", failed, check=False)  # Refused if it is the previous one, because that has two names.
            fail(f"the new version did not start, so the previous one runs again. {problem}")
        private(state("settings.json"), json.dumps({**load("settings.json"), "revision": revision()}, indent=2))
        if oldest:
            run("docker", "image", "rm", oldest, check=False)
    print(f"Updated and running. Database changes: {', '.join(sorted(wanted.keys() - applied.keys())) or 'none'}. Phones reconnect by themselves. The previous version stays as {PREVIOUS}.")


def check(_=None):
    base, problems = load("settings.json"), []
    loose = [str(p.relative_to(HOME)) for p in HOME.rglob("*") if not p.is_symlink() and "state/database/" not in str(p) + "/" and p.stat().st_mode & 0o077]
    problems += [f"others can read {name}" for name in loose]
    for part in ("database", "server"):
        said = health(part)
        if said != "running healthy":
            problems.append(f"the {part} is {said or 'missing'}")
    log = run("docker", "logs", "--tail", "4", container("server"), check=False) if "server" in " ".join(problems) else ""
    if "Waiting for Identity" in log:
        problems.append("Notify waits for Identity, which does not answer at " + base["issuer"])
    published = run("docker", "ps", "--filter", f"label=com.docker.compose.project={PROJECT}", "--format", "{{.Ports}}", check=False)
    if "->" in published:
        problems.append("a port is published")
    saved = sorted(BACKUPS.glob("20*")) if BACKUPS.is_dir() else []
    print(f"Address: https://{base['host']}  Identity: {base['issuer']}\nSource: {base['revision']}\nPeople: {', '.join(load('people.json')) or 'none'}\n"
          f"Senders: {', '.join(n for n, s in load('senders.json').items() if not s.get('removed')) or 'none'}\nLast backup: {saved[-1].name if saved else 'none'}")
    for problem in problems:
        print("PROBLEM", problem)
    if problems:
        sys.exit(1)
    print("Everything is as it should be.")


def backup(_=None):
    """The whole running database, checked file by file, and the files that belong to it."""
    os.umask(0o077)
    with alone():
        BACKUPS.mkdir(mode=0o700, exist_ok=True)
        name = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime())
        part = BACKUPS / (name + ".part")
        part.mkdir(mode=0o700)
        try:
            with open(part / "database.tar", "wb") as file:
                made = subprocess.run(["docker", "exec", container("database"), "pg_basebackup", "-U", "postgres", "-D", "-", "-F", "tar", "-X", "fetch", "-c", "fast"], stdout=file, stderr=subprocess.DEVNULL, timeout=1800)
            if made.returncode:
                fail("the database could not be copied")
            files = ["state/" + n for n in ("settings.json", "people.json", "senders.json", "registered", "ready", "ca.crt", "server", "database-secrets", "sender-secrets") if state(n).exists()]
            run("tar", "-C", HOME, "-cf", part / "files.tar", *files)
            sums = {n: hashlib.file_digest(open(part / n, "rb"), "sha256").hexdigest() for n in ("database.tar", "files.tar")}
            private(part / "manifest.json", json.dumps({"host": load("settings.json")["host"], "made": name, "migrations": list(migrations(HOME / "storage")), "sha256": sums}, indent=2))
            part.rename(BACKUPS / name)
        finally:
            shutil.rmtree(part, ignore_errors=True)
        for old in sorted(BACKUPS.glob("20*"))[:-KEEP_BACKUPS]:
            shutil.rmtree(old)
    print(f"Saved in {BACKUPS / name}. These files hold alerts and every secret of Notify. Copy them only into encrypted backups.")


def restore(args):
    """Put a backup into a new installation that nobody has used yet."""
    folder = Path(args.folder)
    if not (folder / "manifest.json").is_file():
        fail("that is not a backup")
    manifest = json.loads((folder / "manifest.json").read_text(encoding="utf-8"))
    if manifest["host"] != load("settings.json")["host"] or load("people.json"):
        fail("restore needs a new installation with the same host name and without people")
    for name, wanted in manifest["sha256"].items():
        if hashlib.file_digest(open(folder / name, "rb"), "sha256").hexdigest() != wanted:
            fail(f"{name} is damaged")
    known = migrations(HOME / "storage")
    # Backups from before they named their database changes all had the first twelve.
    had = manifest.get("migrations") or [name for name in known if name < "013"]
    if set(had) - known.keys():
        fail("that backup is from a newer version of Notify. Install that version")
    with alone():
        mine = load("settings.json")
        compose("down")
        shutil.rmtree(state("database"))
        for name in ("server", "database-secrets"):
            shutil.rmtree(state(name))
        run("tar", "-C", HOME, "-xf", folder / "files.tar")
        # The network and the source belong to this installation. Everything else is from the backup.
        private(state("settings.json"), json.dumps({**load("settings.json"), "identity_network": mine["identity_network"], "revision": mine["revision"]}, indent=2))
        (state("database") / "pg").mkdir(parents=True, mode=0o700)
        run("tar", "-C", state("database/pg"), "-xf", folder / "database.tar")
        compose("run", "--rm", "--no-deps", "-T", "--entrypoint", "pg_verifybackup", "database", "-q", "/data/pg")
        compose("up", "--detach", "--wait", "database")
        print(sql((HOME / "storage/after-restore.sql").read_text(encoding="utf-8")))
        for name in sorted(known.keys() - set(had)):
            sql(known[name])
        ca = base64.b64encode(run("openssl", "x509", "-in", state("ca.crt"), "-outform", "DER", text=False)).decode()
        private(HOME / "notify.caddy", re.sub(r"trust_der \S+", "trust_der " + ca, (HOME / "notify.caddy").read_text(encoding="utf-8")))
    print("Restored. Next: register, start. If the web server already has Notify's part, replace it with the new notify.caddy.")


def remove(args):
    host = load("settings.json")["host"]
    if args.confirm != host:
        fail(f"this deletes every alert and account of Notify, not its backups. Repeat with --confirm {host}")
    joined = json.loads(run("docker", "network", "inspect", INGRESS))[0]["Containers"] if INGRESS in networks() else {}
    others = [c["Name"] for c in joined.values() if c["Name"] != container("server")]
    if others:
        fail(f"first disconnect {', '.join(others)} from {INGRESS}")
    compose("down", "--volumes")
    for network in {INGRESS, OUTGOING} & networks():
        run("docker", "network", "rm", network)
    run("docker", "image", "rm", IMAGE, PREVIOUS, check=False)
    shutil.rmtree(HOME)
    print("Removed. Identity still knows Notify's app and senders. Backups are kept in " + str(BACKUPS))


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest="command", required=True)
    one = commands.add_parser("install", help="prepare everything. Starts only the database")
    one.add_argument("--host", required=True, help="public name of Notify, such as notify.example.org")
    one.add_argument("--issuer", required=True, help="Identity's issuer, such as https://identity.example.org/realms/family")
    one.add_argument("--identity-network", help="Docker network on which Identity answers under its own name. Without it, Notify uses the internet")
    commands.add_parser("register", help="tell Identity about Notify, its app and its senders. Restarts Identity once")
    commands.add_parser("add-person", help="let an Identity account use Notify").add_argument("name")
    two = commands.add_parser("add-sender", help="let a service send alerts. Restarts Identity once")
    two.add_argument("id", help="for example home-server")
    two.add_argument("--title", required=True, help="name that people see")
    two.add_argument("--topic", action="append", required=True)
    two.add_argument("--to", required=True, metavar="PERSON", help="one person. For a second one, add a second sender")
    commands.add_parser("remove-person", help="take away an account's access").add_argument("name")
    commands.add_parser("remove-sender", help="refuse a service from now on").add_argument("id")
    for name, text in (("start", "start, or start again"), ("stop", "stop without losing anything"), ("check", "look for problems"), ("backup", "save everything"),
                       ("update", "bring the installation to the source next to this file. Makes a backup first")):
        commands.add_parser(name, help=text)
    commands.add_parser("restore", help="put a backup into a new installation").add_argument("folder")
    commands.add_parser("remove", help="delete the installation").add_argument("--confirm", default="")
    args = parser.parse_args()
    os.umask(0o077)
    {"install": install, "register": register, "add-person": add_person, "add-sender": add_sender, "remove-person": remove_person, "remove-sender": remove_sender, "start": start, "stop": stop, "check": check, "backup": backup, "update": update, "restore": restore,
     "remove": remove}[args.command](args)


if __name__ == "__main__":
    main()
