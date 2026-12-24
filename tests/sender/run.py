#!/usr/bin/env python3
"""The sender against made-up Identity and Notify servers on this machine. Needs Python and OpenSSL only."""
import http.server
import json
import os
from pathlib import Path
import resource
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse

TOOL = Path(__file__).resolve().parents[2] / "clients/sender/gc_notify.py"
work = Path(tempfile.mkdtemp())
work.chmod(0o700)
SECRET, TOKEN, TITLE, BODY = "made-up-client-word", "made-up-access-word", "Backup of the attic failed", "Drive 3 äöü 🚨 is full"
checks = 0


def check(value, label):
    global checks
    if not value:
        raise SystemExit("FAIL " + label)
    checks += 1
    print("PASS sender " + label)


def openssl(*args):
    subprocess.run(["openssl", *map(str, args)], check=True, capture_output=True)


for ca in ("ca", "other"):
    openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", f"/CN={ca}", "-keyout", work / f"{ca}.key", "-out", work / f"{ca}.crt", "-addext", "keyUsage=critical,keyCertSign,cRLSign")
openssl("req", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=localhost", "-keyout", work / "tls.key", "-out", work / "tls.csr")
(work / "ext").write_text("subjectAltName=DNS:localhost\nextendedKeyUsage=serverAuth\nbasicConstraints=critical,CA:false\nkeyUsage=critical,digitalSignature,keyEncipherment\nsubjectKeyIdentifier=hash\nauthorityKeyIdentifier=keyid\n")
openssl("x509", "-req", "-in", work / "tls.csr", "-CA", work / "ca.crt", "-CAkey", work / "ca.key", "-CAcreateserial", "-days", "1", "-extfile", work / "ext", "-out", work / "tls.crt")


class Server(http.server.BaseHTTPRequestHandler):
    """Both servers in one. `plan` holds the next answers of Notify; without one it accepts."""
    protocol_version = "HTTP/1.1"
    plan, asked, accepted, tokens, signs = [], [], {}, 0, []

    def log_message(self, *args):
        pass

    def answer(self, status, body, headers=()):
        data = json.dumps(body).encode()
        self.send_response(status)
        for name, value in headers:
            self.send_header(name, value)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == "/realms/home/.well-known/openid-configuration":
            return self.answer(200, {"issuer": issuer, "token_endpoint": issuer + "/token"})
        self.answer(200 if self.path == "/health/ready" else 404, {})

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        if self.path == "/realms/home/token":
            Server.tokens += 1
            Server.signs.append(dict(urllib.parse.parse_qsl(body.decode())))
            return self.answer(200, {"access_token": f"{TOKEN}-{Server.tokens}"}) if Server.signs[-1]["client_secret"] == SECRET else self.answer(401, {"error": SECRET})
        if self.path != "/v1/notifications":
            return self.answer(404, {})
        key = self.headers["Idempotency-Key"]
        Server.asked.append((key, body, self.headers["Authorization"]))
        step = Server.plan.pop(0) if Server.plan else "accept"
        if step == "never answer":
            return time.sleep(30)
        if step in ("accept", "accept and hang up"):
            if Server.accepted.setdefault(key, body) != body:
                return self.answer(409, {"error": "idempotency_conflict"})
            if step == "accept":
                return self.answer(201, {"eventId": "e", "created": True})
            self.close_connection = True
            return self.connection.shutdown(2)
        self.answer(step, {"error": "x"}, [("Retry-After", "1")] if step == 429 else [("Location", notify + "/elsewhere")] if step == 307 else [])


httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Server)
context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
context.load_cert_chain(work / "tls.crt", work / "tls.key")
httpd.socket = context.wrap_socket(httpd.socket, server_side=True)
threading.Thread(target=httpd.serve_forever, daemon=True).start()
notify = f"https://localhost:{httpd.server_address[1]}"
issuer = notify + "/realms/home"
folder = work / "waiting"
(work / "word").write_text(SECRET + "\n")
(work / "word").chmod(0o600)
good = {"notify": notify, "issuer": issuer, "clientId": "attic", "secretFile": str(work / "word"), "rootCertificate": str(work / "ca.crt"), "waitingFolder": str(folder)}
shown = []


def full_disk():
    """No file can take a single byte, which is what a full disk looks like to a program."""
    resource.setrlimit(resource.RLIMIT_FSIZE, (0, 0))


def almost_full_disk():
    """Room for the small list of recent alerts, but not for a long alert."""
    resource.setrlimit(resource.RLIMIT_FSIZE, (1500, 1500))


def tool(*args, settings=good, feed=None, before=None):
    (work / "settings.json").write_text(json.dumps(settings) if not isinstance(settings, str) else settings)
    done = subprocess.run([sys.executable, "-I", "-B", str(TOOL), "--settings", str(work / "settings.json"), *args], capture_output=True, input=feed, timeout=60, preexec_fn=before,
                          env={"HOME": str(work), "PATH": f"{work}/bin:" + os.environ["PATH"], "LANG": "C.UTF-8", "HTTPS_PROXY": "http://127.0.0.1:9"})
    done.stdout, done.stderr = done.stdout.decode(), done.stderr.decode()
    shown.append(done.stdout + done.stderr)
    assert "Traceback" not in done.stderr, done.stderr
    return done


def send(title=TITLE, *more, topic="servers/backup", settings=good, feed=None, before=None):
    return tool("send", "--topic", topic, "--title", title, *more, settings=settings, feed=feed, before=before)


def waiting(kind="alert"):
    return sorted(folder.glob("*." + kind))


def reset(*plan):
    Server.plan, Server.asked, Server.accepted, Server.tokens, Server.signs = list(plan), [], {}, 0, []


# A made-up systemctl, for `failed`.
(work / "bin").mkdir()
(work / "bin/systemctl").write_text(f"""#!/bin/sh
[ "$1 $2" = "--user show" ] && cat "{work}/facts" 2>/dev/null
""")
(work / "bin/systemctl").chmod(0o700)

# The ordinary way.
check(tool("check").returncode == 0 and not Server.asked, "check signs in and sends nothing")
done = send(TITLE, "--body", BODY, "--level", "critical")
sent = json.loads(Server.asked[0][1])
check(done.returncode == 0 and done.stdout + done.stderr == "" and not waiting(), "an alert is sent in silence and nothing stays behind")
check(sent["topic"] == "servers/backup" and set(sent) == {"topic", "payload"} and {k: sent["payload"][k] for k in ("title", "body", "level")} == {"title": TITLE, "body": BODY, "level": "critical"}
      and sent["payload"]["happened"][:2] == "20", "topic, title, text, level and time arrive intact")
check(Server.signs[-1] == {"grant_type": "client_credentials", "client_id": "attic", "client_secret": SECRET, "scope": "notify.events.publish"} and Server.asked[0][2] == f"Bearer {TOKEN}-2", "it asks only for the permission to publish")
send("From a pipe\n second line", "--body", "-", feed=("line one\r\nline two\x07\x00\n" + "ü" * 9000).encode())
pipe = json.loads(Server.asked[-1][1])["payload"]
check(pipe["title"] == "From a pipe  second line" and pipe["body"].startswith("line one\nline two\nü") and pipe["body"].endswith("… (shortened)") and len(Server.asked[-1][1]) < 16384, "text from a pipe is cleaned and shortened")

reset()
check(send("Broken text", "--body", "-", feed=b"log \xff\xfe end").returncode == 0 and json.loads(Server.asked[0][1])["payload"]["body"] == "log \ufffd\ufffd end", "text with broken characters still arrives")

# Outages, and answers that get lost.
for plan, label in (([503], "Notify is not ready"), (["accept and hang up"], "the connection breaks after Notify accepted the alert"), ([307], "a redirect is not followed"), ([403], "the permission is still missing"),
                    ([429] * 4, "Notify stays too busy"), ([500], "Notify has a fault")):
    reset(*plan)
    done = send()
    check(done.returncode == 75 and len(waiting()) == 1 and "stored and will be sent later" in done.stderr, f"{label}: the alert is kept")
    done = tool("send-waiting")
    keys = {(key, body) for key, body, _ in Server.asked}
    check(done.returncode == 0 and not waiting() and len(keys) == 1 and len(Server.accepted) == 1, f"{label}: sent later with the same key and text, and accepted once")
reset(429, 429)
check(send().returncode == 0 and len(Server.asked) == 3, "a short limit is waited out")


def titles():
    return [json.loads(body)["payload"]["title"] for _, body, _ in Server.asked]


reset(503)
send("one")
Server.plan = [503]
send("two")
check(len(waiting()) == 2 and titles() == ["one", "one"], "after the first failure the others are not tried for nothing")
reset()
check(send("three", "--level", "critical").returncode == 0 and titles() == ["three", "one", "two"] and Server.tokens == 1 and not waiting(), "the next alert takes the waiting ones along, critical first, with one sign-in")
reset(503)
send("one")
Server.plan = [503]
send("two")
reset("accept", 401)
check(tool("send-waiting").returncode == 0 and Server.tokens == 2 and len(Server.accepted) == 2, "a token that ran out is renewed once")
reset(403)
send("closed", topic="servers/closed")
reset(403)
check(send("open").returncode == 0 and len(waiting()) == 1 and titles() == ["closed", "open"], "one topic without permission does not hold back the others")
waiting()[0].unlink()

# Alerts that will never be accepted, and alerts that are too old.
reset(400)
done = send("impossible")
check(done.returncode == 1 and not waiting() and len(waiting("refused")) == 1 and "refused the alert (400)" in done.stderr, "a refused alert is reported and set aside")
reset()
check(tool("send-waiting").returncode == 0 and not Server.asked, "and it is not tried again")
reset(503)
send("old")
old = json.loads(waiting()[0].read_text())
waiting()[0].write_text(json.dumps({**old, "stored": time.time() - 73 * 3600}))
(folder / "1.alert").write_text('{"half')
(folder / "1.alert").chmod(0o600)
reset()
done = tool("send-waiting")
check(done.returncode == 0 and not Server.asked and not waiting() and "72 hours" in done.stderr and len(waiting("damaged")) == 1, "an alert that waited three days is dropped and said so, and a damaged file is set aside")

# Repeats of the same trouble.
reset()
check(send("again", "--repeat-after", "60").returncode == 0 and len(Server.asked) == 1, "the first of several equal alerts is sent")
done = send("again", "--body", "other text", "--repeat-after", "60")
check(done.returncode == 0 and "Skipped" in done.stderr and len(Server.asked) == 1, "the same trouble soon afterwards is skipped")
send("again", "--repeat-after", "60", "--level", "critical")
send("again", "--repeat-after", "60", topic="servers/other")
check(len(Server.asked) == 3, "but not when it became worse or concerns something else")
recent = json.loads((folder / "recent.json").read_text())
(folder / "recent.json").write_text(json.dumps({k: v - 3601 for k, v in recent.items()}))
check(send("again", "--repeat-after", "60").stderr == "" and len(Server.asked) == 4, "and not when enough time has passed")

# A disk that is full. It may be the very thing to report.
reset()
done = send("full", "--repeat-after", "60", before=full_disk)
check(done.returncode == 0 and titles() == ["full"] and "could not be stored" in done.stderr and not waiting() and not waiting("part"), "an alert that cannot be stored is sent at once")
reset(503)
done = send("full and down", "--repeat-after", "60", before=full_disk)
check(done.returncode == 1 and "neither stored nor sent" in done.stderr and not waiting() and not waiting("part"), "if that fails too, it says that the alert is lost")
reset()
check(send("full and down", "--repeat-after", "60").stderr == "" and titles() == ["full and down"], "an alert that could not be stored is not remembered, so the next one is sent")
(folder / "recent.json").unlink()
reset(503)
done = send("long", "--body", "x" * 3000, "--repeat-after", "60", before=almost_full_disk)
check(done.returncode == 1 and not waiting(), "a long alert does not fit on an almost full disk")
reset()
check(send("long", "--body", "x" * 3000, "--repeat-after", "60").stderr == "" and titles() == ["long"], "and it is not remembered either, although there was room for that")
(folder / "recent.json.part").mkdir()
reset()
done = send("forgotten", "--repeat-after", "60")
check(done.returncode == 0 and titles() == ["forgotten"] and "may be repeated" in done.stderr, "an alert that cannot be remembered is still sent")
(folder / "recent.json.part").rmdir()

# What is left behind is removed after a while.
reset(503)
send("good one")
whole = json.loads(waiting()[0].read_text())
for number, change in enumerate(({"stored": None}, {"stored": "x"}, {"key": 1}, {"topic": None}, {"payload": {}})):
    broken = {k: v for k, v in {**whole, **change}.items() if v is not None}
    (folder / f"{number:020d}-broken.alert").write_text(json.dumps(broken))
(folder / "00000000000000000009-dead.alert.part").write_text('{"half')
reset()
check(tool("send-waiting").returncode == 0 and titles() == ["good one"] and len(waiting("damaged")) == 6 and not waiting("part"), "incomplete files are set aside and do not hold back the others")
now = time.time()
for path, days in zip(waiting("damaged"), (31, 31, 29, 29, 29, 29)):
    os.utime(path, (now - days * 86400,) * 2)
os.utime(waiting("refused")[0], (now - 29 * 86400,) * 2)
done = tool("send-waiting")
check(len(waiting("damaged")) == 4 and len(waiting("refused")) == 1 and "2 refused or damaged" in done.stderr, "refused and damaged alerts are removed after 30 days, and it says so")
for number in range(120):
    (folder / f"{number:020d}-many.refused").write_text("{}")
    os.utime(folder / f"{number:020d}-many.refused", (now - 86400 - number,) * 2)
tool("send-waiting")
check(len(waiting("refused")) + len(waiting("damaged")) == 100 and (folder / f"{0:020d}-many.refused").exists() and not (folder / f"{119:020d}-many.refused").exists(), "at most the newest 100 are kept")
for path in waiting("refused") + waiting("damaged"):
    path.unlink()
(folder / "1.refused").write_text("{}")
(folder / "1.damaged").write_text("{")
for path in (folder / "1.refused", folder / "1.damaged"):
    path.chmod(0o600)

# Several at once, and a sudden end.
reset()
(work / "settings.json").write_text(json.dumps(good))
crowd = [subprocess.Popen([sys.executable, "-I", "-B", str(TOOL), "--settings", str(work / "settings.json"), "send", "--topic", "servers/crowd", "--title", f"crowd {n}"], stderr=subprocess.PIPE) for n in range(8)]
check([p.wait(60) for p in crowd] == [0] * 8 and sorted(titles()) == [f"crowd {n}" for n in range(8)] and not waiting(), "eight senders at once send eight alerts, each once")
reset("never answer")
victim = subprocess.Popen([sys.executable, "-I", "-B", str(TOOL), "--settings", str(work / "settings.json"), "send", "--topic", "servers/backup", "--title", "sudden end"])
until = time.time() + 20
while not Server.asked and time.time() < until:
    time.sleep(0.05)
victim.kill()
victim.wait()
key = Server.asked[0][0]
check(len(waiting()) == 1 and tool("send-waiting").returncode == 0 and Server.asked[-1][0] == key and len(Server.accepted) == 1, "a sender that is killed while sending loses nothing")

# Doubtful servers and settings.
for change, label in (({"rootCertificate": str(work / "other.crt")}, "certificate is not trusted"), ({"notify": "https://localhost:9"}, "no connection"), ({"issuer": notify + "/realms/other"}, "Identity answered 404")):
    reset()
    done = send(settings={**good, **change})
    check(done.returncode == 75 and label in done.stderr and not Server.accepted, f"kept: {label}")
    check(tool("send-waiting").returncode == 0 and len(Server.accepted) == 1, "and sent once that is repaired")
(work / "wrong").write_text("something else")
(work / "wrong").chmod(0o600)
reset()
done = send(settings={**good, "secretFile": str(work / "wrong")})
check(done.returncode == 75 and "did not accept this sender (401)" in done.stderr and not Server.asked, "a wrong secret never reaches Notify")
(work / "word").chmod(0o644)
done = tool("send-waiting")
check(done.returncode == 75 and "closed to everyone else" in done.stderr, "a secret that others can read is not used")
(work / "word").chmod(0o600)
tool("send-waiting")
reset()
for change, label in (({"notify": notify.replace("https", "http")}, "address without encryption"), ({"notify": notify + "/x"}, "path in the address"), ({"issuer": "https://me:word@localhost/realms/home"}, "password in an address"),
                      ({"extra": "x"}, "unknown setting"), ({"jobs": {"backup": "x"}}, "a job that is no service"), ({"jobs": {"backup.service": ""}}, "a job without a name"), ({"jobs": "x"}, "jobs that are no list"), ({"clientId": ""}, "empty setting"), ({"secretFile": "word"}, "relative path"), ({"rootCertificate": str(work / "word")}, "file that is no certificate")):
    check(send(settings={**good, **change}).returncode == 2, "refused settings: " + label)
check(send(settings="{").returncode == 2 and send(settings={k: v for k, v in good.items() if k != "issuer"}).returncode == 2, "refused settings: broken and incomplete")
for topic in ("Servers/backup", "servers//backup", "/servers", "servers/", "a" * 65, "servers/backup\n", "/".join("a" * 9)):
    assert send(topic=topic).returncode == 2, topic
check(send("  \n ").returncode == 2 and send("x", "--repeat-after", "0").returncode == 2 and not Server.asked and not waiting(), "impossible topics, an empty title and an impossible time are refused")
check(oct(folder.stat().st_mode)[-3:] == "700" and all(oct(f.stat().st_mode)[-3:] == "600" for f in folder.iterdir()), "only this account can read what is stored")
folder.chmod(0o755)
check(send().returncode == 2 and not Server.asked, "a folder that others can read is not used")
folder.chmod(0o700)

# A service that failed.
def fails(unit, facts, *more, settings=good):
    (work / "facts").write_text(facts)
    reset()
    result = tool("failed", unit, *more, settings=settings)
    return result, json.loads(Server.asked[0][1]) if Server.asked else None


for path in folder.iterdir():
    if path.suffix != ".refused" and path.suffix != ".damaged":
        path.unlink()
done, alert = fails("attic-copy@full.service", "Description=Copy of the attic\nResult=exit-code\nExecMainStatus=3\n")
check(done.returncode == 0 and alert["topic"] == "servers/failures" and alert["payload"]["title"] == "Copy of the attic failed" and alert["payload"]["level"] == "warning"
      and alert["payload"]["body"].startswith("It ended with error 3.\n\nService: attic-copy@full.service\nComputer: "), "a failed service is named by its description, with the reason")
done, alert = fails("attic-copy@full.service", "Description=Copy of the attic\nResult=exit-code\nExecMainStatus=3\n")
check(done.returncode == 0 and alert is None and "Skipped" in done.stderr, "and not again within the hour")
named = {**good, "jobs": {"attic-copy@full.service": "Nightly copy"}}
done, alert = fails("attic-copy@full.service", "Description=Copy of the attic\nResult=timeout\nExecMainStatus=0\n", "--level", "critical", settings=named)
check(alert["payload"]["title"] == "Nightly copy failed" and alert["payload"]["level"] == "critical" and alert["payload"]["body"].startswith("It took too long"), "the name that people know wins")
done, alert = fails("other.service", "broken line without a sign")
check(done.returncode == 0 and alert["payload"]["title"] == "other.service failed" and alert["payload"]["body"].startswith("The reason is not known."), "without any facts the alert still goes out")
for unit in ("other", "a b.service", "--help.service/x", "../x.service", ""):
    done, alert = fails(unit, "")
    assert done.returncode == 2 and alert is None, unit
check(True, "names that are no service are refused")

for number in range(500):
    (folder / f"{number:020d}-x.alert").write_text(json.dumps({"key": f"k{number}", "topic": "servers/flood", "payload": {"title": "flood", "level": "info"}, "stored": time.time()}))
done = send("one too many")
check(done.returncode == 2 and "500 alerts are waiting" in done.stderr, "a flood does not fill the disk")
counted = json.loads(tool("status").stdout)
check(counted["waiting"] == 500 and counted["refused"] == 1 and counted["damaged"] == 1, "status counts and shows no text")
everything = "".join(shown)
check(not any(word in everything for word in (SECRET, TOKEN, TITLE, "Drive 3", "sudden end", "impossible")), "no secret, token or alert text was ever shown")
print(f"SENDER_TEST_PASSED {checks} checks")
httpd.shutdown()
subprocess.run(["rm", "-r", str(work)], check=True)
