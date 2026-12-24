#!/usr/bin/env python3
"""Send alerts to GoreeCloud Notify from a server or a script.

An alert is stored in a private folder first and leaves it only after Notify accepted it. If Notify cannot be
reached, the alert waits there. Repeats use the same key, so an alert never appears twice. Needs only Python.
"""
import argparse
from contextlib import contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import socket
import ssl
import stat
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

SENT, FAILED, USAGE, WAITING = 0, 1, 2, 75  # 75 is the usual code for "try again later".
TOPIC = re.compile(r"[a-z0-9][a-z0-9_-]{0,63}(/[a-z0-9][a-z0-9_-]{0,63}){0,7}")
UNIT = re.compile(r"[A-Za-z0-9:_.\\@-]{1,240}\.(service|timer|mount|path|socket)")
LEVELS = ("info", "warning", "critical")
SCOPE = "notify.events.publish"
NEEDED, OPTIONAL = {"notify", "issuer", "clientId", "secretFile"}, {"rootCertificate", "waitingFolder", "jobs"}
MOST_WAITING, KEEP_HOURS, LONGEST_BODY = 500, 72, 3500
MOST_ASIDE, ASIDE_DAYS = 100, 30  # Refused and damaged alerts still hold their text.


class Problem(Exception):
    """A message for the operator. Never holds alert text, a token or a secret."""


class TryLater(Problem):
    """Notify or Identity cannot take the alert now."""


class Refused(Problem):
    """Notify will never take this alert."""


def clean(text, limit):
    """Text that Notify accepts: no control characters except line breaks and tabs, no broken characters, not too long."""
    text = text.encode("utf-8", "replace").decode("utf-8").replace("\r\n", "\n")
    text = "".join(c for c in text if c in "\n\t" or ord(c) >= 32 and ord(c) != 127).strip()
    return text if len(text) <= limit else text[:limit - 14].rstrip() + " … (shortened)"


def origin(url, name):
    parts = urllib.parse.urlsplit(url if isinstance(url, str) else "")
    if parts.scheme != "https" or not parts.hostname or parts.username or parts.query or parts.fragment:
        raise Problem(f"'{name}' must be a plain https address")
    return f"{parts.scheme}://{parts.netloc}", parts.path.rstrip("/")


def private(path, what, folder=False):
    """Refuse files that another account could read or change."""
    try:
        info = os.lstat(path)
    except OSError:
        raise Problem(f"the {what} does not exist: {path}") from None
    if not (stat.S_ISDIR if folder else stat.S_ISREG)(info.st_mode) or info.st_uid not in (0, os.getuid()) or info.st_mode & 0o077:
        raise Problem(f"the {what} must belong to this account and be closed to everyone else: {path}")


def remove(path):
    try:
        path.unlink()
        return True
    except OSError:
        return False


class Settings:
    def __init__(self, path):
        try:
            values = json.loads(Path(path).read_text(encoding="utf-8"))
        except OSError:
            raise Problem(f"the settings cannot be read: {path}") from None
        except ValueError:
            raise Problem(f"the settings are not valid JSON: {path}") from None
        self.jobs = values.pop("jobs", {}) if isinstance(values, dict) else {}
        if not isinstance(self.jobs, dict) or not all(UNIT.fullmatch(unit) and isinstance(name, str) and name.strip() for unit, name in self.jobs.items()):
            raise Problem("'jobs' names a service and what people call it, such as {\"backup.service\": \"Nightly backup\"}")
        if not isinstance(values, dict) or not NEEDED <= set(values) <= NEEDED | OPTIONAL or not all(isinstance(v, str) and v for v in values.values()):
            raise Problem(f"the settings need exactly {', '.join(sorted(NEEDED))}, and may have {', '.join(sorted(OPTIONAL))}")
        self.notify, path = origin(values["notify"], "notify")
        if path:
            raise Problem("'notify' must not have a path")
        self.issuer = "".join(origin(values["issuer"], "issuer"))
        self.client, self.secret_file = values["clientId"], values["secretFile"]
        self.folder = Path(values.get("waitingFolder") or Path.home() / ".local/state/goreecloud-notify-sender")
        if not self.folder.is_absolute() or not os.path.isabs(self.secret_file):
            raise Problem("'waitingFolder' and 'secretFile' must be full paths")
        try:
            self.tls = ssl.create_default_context(cafile=values.get("rootCertificate"))
        except (OSError, ssl.SSLError):
            raise Problem("'rootCertificate' cannot be used") from None
        self.tls.minimum_version = ssl.TLSVersion.TLSv1_2

    def secret(self):
        private(self.secret_file, "secret file")
        return Path(self.secret_file).read_text(encoding="utf-8").strip()


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


class Notify:
    """The connection to Identity and Notify. The access token stays in memory."""

    def __init__(self, settings):
        self.settings, self.token = settings, None
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPSHandler(context=settings.tls), NoRedirect())

    def call(self, name, url, data=None, headers=None):
        """Status, JSON and headers. Any doubt about the outcome is TryLater."""
        try:
            try:
                answer = self.opener.open(urllib.request.Request(url, data=data, headers=headers or {}), timeout=15)
            except urllib.error.HTTPError as error:
                answer = error
            with answer:
                text = answer.read(65536)
                try:
                    body = json.loads(text)
                except ValueError:
                    body = {}
                return answer.status, body if isinstance(body, dict) else {}, answer.headers
        except urllib.error.URLError as error:
            why = "its certificate is not trusted" if isinstance(error.reason, ssl.SSLCertVerificationError) else "no connection"
            raise TryLater(f"{name} cannot be reached: {why}") from None
        except (OSError, ValueError, EOFError) as error:  # A broken answer. The alert may have been accepted.
            raise TryLater(f"{name} did not finish its answer ({type(error).__name__})") from None
        except Exception as error:  # http.client has its own family of errors.
            raise TryLater(f"{name} gave an unusable answer ({type(error).__name__})") from None

    def sign_in(self):
        status, found, _ = self.call("Identity", self.settings.issuer + "/.well-known/openid-configuration")
        if status != 200:
            raise TryLater(f"Identity answered {status}")
        if found.get("issuer") != self.settings.issuer or not isinstance(found.get("token_endpoint"), str) \
                or not found["token_endpoint"].startswith(self.settings.issuer + "/"):
            raise TryLater("Identity describes itself in an unexpected way")
        form = urllib.parse.urlencode({"grant_type": "client_credentials", "client_id": self.settings.client, "client_secret": self.settings.secret(), "scope": SCOPE})
        status, answer, _ = self.call("Identity", found["token_endpoint"], form.encode(), {"Content-Type": "application/x-www-form-urlencoded"})
        if status != 200 or not isinstance(answer.get("access_token"), str):
            raise TryLater(f"Identity did not accept this sender ({status})")
        self.token = answer["access_token"]

    def publish(self, alert):
        body = json.dumps({"topic": alert["topic"], "payload": alert["payload"]}, ensure_ascii=False).encode()
        renewed = self.token is None
        if renewed:
            self.sign_in()
        for attempt in range(4):
            status, answer, headers = self.call("Notify", self.settings.notify + "/v1/notifications", body, {
                "Authorization": "Bearer " + self.token, "Idempotency-Key": alert["key"], "Content-Type": "application/json"})
            if status in (200, 201) and isinstance(answer.get("eventId"), str):
                return
            if status == 401 and not renewed:  # Tokens last a few minutes.
                renewed = True
                self.sign_in()
            elif status == 429 and attempt < 3:
                wait = headers.get("Retry-After", "")
                time.sleep(min(int(wait), 10) if wait.isascii() and wait.isdigit() else 1)
            elif status in (400, 409, 413, 415):
                raise Refused(f"Notify refused the alert ({status})")
            else:
                # Also 403: a missing permission can still be given, and the alert is not lost meanwhile.
                raise TryLater(f"Notify answered {status}" + (": this sender may not send to this topic" if status == 403 else ""))
        raise TryLater("Notify is too busy")


class Waiting:
    """The private folder of alerts that Notify has not accepted yet."""

    def __init__(self, folder):
        self.folder = folder
        if not folder.exists():
            folder.mkdir(parents=True, mode=0o700, exist_ok=True)
        private(folder, "waiting folder", folder=True)

    @contextmanager
    def alone(self):
        """Only one process stores or sends at a time."""
        with open(os.open(self.folder / "lock", os.O_WRONLY | os.O_CREAT, 0o600), "w") as lock:
            until = time.monotonic() + 60
            while True:
                try:
                    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    break
                except BlockingIOError:
                    if time.monotonic() > until:
                        raise TryLater("another sender is still busy") from None
                    time.sleep(0.1)
            yield

    def write(self, name, value):
        """Complete or not at all, also when the power fails."""
        part = self.folder / (name + ".part")
        try:
            with open(os.open(part, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as file:
                json.dump(value, file, ensure_ascii=False)
                file.flush()
                os.fsync(file.fileno())
            part.replace(self.folder / name)
        except OSError:
            remove(part)
            raise
        handle = os.open(self.folder, os.O_RDONLY)
        try:
            os.fsync(handle)
        finally:
            os.close(handle)

    def alerts(self):
        """Critical ones first, then the oldest."""
        found = []
        for path in self.folder.glob("*.alert"):
            try:
                alert = json.loads(path.read_text(encoding="utf-8"))
                if not all(isinstance(alert[k], kind) for k, kind in (("key", str), ("topic", str), ("stored", (int, float)))) or not alert["payload"]:
                    raise ValueError("incomplete")
                found.append((alert["payload"].get("level") != "critical", path.name, path, alert))
            except FileNotFoundError:
                pass  # Another process sent it meanwhile.
            except (OSError, ValueError, KeyError, AttributeError, TypeError):
                path.replace(path.with_suffix(".damaged"))
        return [(path, alert) for _, _, path, alert in sorted(found, key=lambda f: f[:2])]

    def tidy(self):
        """Remove what a sudden end left half written, and old alerts that were set aside. Returns how many of those.
        Only for the process that is alone: nobody else can be writing then."""
        for path in self.folder.glob("*.part"):
            remove(path)
        aside = []
        for path in (*self.folder.glob("*.refused"), *self.folder.glob("*.damaged")):
            try:
                aside.append((path.stat().st_mtime, path))
            except OSError:
                pass
        aside.sort(reverse=True)
        limit = time.time() - ASIDE_DAYS * 86400
        return sum(remove(path) for place, (written, path) in enumerate(aside) if place >= MOST_ASIDE or written < limit)

    def recent(self, alert):
        """When the same topic, title and level were last stored, or 0, and a function that remembers this one."""
        path, now = self.folder / "recent.json", time.time()
        try:
            recent = {k: v for k, v in json.loads(path.read_text(encoding="utf-8")).items() if now - 7 * 86400 < v <= now}
        except (OSError, ValueError, AttributeError, TypeError):
            recent = {}
        mark = hashlib.sha256(json.dumps([alert["topic"], alert["payload"].get("title"), alert["payload"]["level"]]).encode()).hexdigest()
        return recent.get(mark, 0), lambda: self.write(path.name, {**recent, mark: now})


def deliver(settings, waiting, said):
    """Send everything that waits. Returns the names that are still waiting and those that were refused."""
    left, refused, notify, trouble = [], [], Notify(settings), None
    for path, alert in waiting.alerts():
        if time.time() - alert["stored"] > KEEP_HOURS * 3600:
            path.unlink()
            said(f"An alert waited longer than {KEEP_HOURS} hours and was dropped.")
        elif trouble:
            left.append(path.name)
        else:
            try:
                notify.publish(alert)
                path.unlink()
            except Refused as error:
                path.replace(path.with_suffix(".refused"))
                refused.append(path.name)
                said(f"{error}. It is kept as {path.with_suffix('.refused').name}.")
            except Problem as error:
                left.append(path.name)
                # The others would fail in the same way, except when only this topic is closed.
                trouble = None if "this topic" in str(error) else error
                said(f"{error}.")
    removed = waiting.tidy()
    if removed:
        said(f"{removed} refused or damaged alerts were removed. They are kept for {ASIDE_DAYS} days, and at most {MOST_ASIDE} of them.")
    return left, refused


def send_unstored(settings, alert, error, said):
    """The last chance of an alert that the disk did not take. A full disk may be the very thing to report."""
    said(f"The alert could not be stored ({error.strerror}). Trying to send it at once.")
    try:
        Notify(settings).publish(alert)
        return SENT
    except Problem as problem:
        said(f"{problem}. The alert was neither stored nor sent.")
        return FAILED


def send(args, settings, waiting, said):
    if not TOPIC.fullmatch(args.topic):
        raise Problem("the topic may hold small letters, digits, '-' and '_', in up to eight parts separated by '/'")
    body = sys.stdin.buffer.read(200_000).decode("utf-8", "replace") if args.body == "-" else args.body
    payload = {"title": clean(args.title, 200).replace("\n", " "), "body": clean(body, LONGEST_BODY), "level": args.level,
               # Alerts can arrive late, so they say when they happened. Fixed here: a repeat must be identical.
               "happened": time.strftime("%Y-%m-%d %H:%M %Z")}
    if not payload["title"]:
        raise Problem("the title is empty")
    if not payload["body"]:
        del payload["body"]
    alert = {"key": secrets.token_hex(16), "topic": args.topic, "payload": payload, "stored": time.time()}
    with waiting.alone():
        if len(waiting.alerts()) >= MOST_WAITING:
            raise Problem(f"{MOST_WAITING} alerts are waiting already. This one was not stored")
        last, remember = waiting.recent(alert)
        if args.repeat_after and time.time() - last < args.repeat_after * 60:
            said("Skipped: the same alert was sent a short time ago.")
            return SENT
        name = f"{time.time_ns():020d}-{alert['key'][:8]}.alert"
        try:
            waiting.write(name, alert)
        except OSError as error:
            return send_unstored(settings, alert, error, said)
        try:
            remember()
        except OSError:
            said("This alert could not be remembered, so it may be repeated.")
        left, refused = deliver(settings, waiting, said)
    if name in refused:
        return FAILED
    if name in left:
        said("The alert is stored and will be sent later.")
        return WAITING
    return SENT


def failed(args, settings, waiting, said):
    """Tell people in plain words that one of this account's services failed. Systemd knows why."""
    if not UNIT.fullmatch(args.unit):
        raise Problem("that is not the name of a service")
    facts = {}
    try:
        shown = subprocess.run(["systemctl", "--user", "show", args.unit, "--property=Description,Result,ExecMainStatus"], capture_output=True, text=True, errors="replace", timeout=20).stdout
        facts = dict(line.split("=", 1) for line in shown.splitlines() if "=" in line)
    except (OSError, subprocess.SubprocessError):
        pass  # An alert without the reason is better than none.
    name = settings.jobs.get(args.unit) or facts.get("Description") or args.unit
    reasons = {"exit-code": f"It ended with error {facts.get('ExecMainStatus')}.", "timeout": "It took too long and was stopped.", "oom-kill": "The computer ran out of memory.",
               "signal": "It was stopped from outside.", "core-dump": "The program crashed.", "watchdog": "It stopped responding.", "start-limit-hit": "It failed too often in a short time."}
    args.title = clean(name, 150) + " failed"
    args.body = f"{reasons.get(facts.get('Result'), 'The reason is not known.')}\n\nService: {args.unit}\nComputer: {socket.gethostname()}"
    return send(args, settings, waiting, said)


def send_waiting(args, settings, waiting, said):
    with waiting.alone():
        left, refused = deliver(settings, waiting, said)
    if left:
        said(f"{len(left)} still waiting.")
    return FAILED if refused else WAITING if left else SENT


def check(args, settings, waiting, said):
    notify = Notify(settings)
    notify.sign_in()
    status, _, _ = notify.call("Notify", settings.notify + "/health/ready")
    if status != 200:
        raise TryLater(f"Notify is not ready ({status})")
    print("Identity accepts this sender, and Notify is ready. Whether a topic is allowed shows only when an alert is sent.")
    return SENT


def status(args, settings, waiting, said):
    alerts = waiting.alerts()
    oldest = max((time.time() - alert["stored"] for _, alert in alerts), default=0)
    print(json.dumps({"waiting": len(alerts), "oldest_hours": round(oldest / 3600, 1), "refused": len(list(waiting.folder.glob("*.refused"))),
                      "damaged": len(list(waiting.folder.glob("*.damaged")))}))
    return SENT


def minutes(text):
    if not (text.isascii() and text.isdigit() and 1 <= int(text) <= 10080):
        raise argparse.ArgumentTypeError("a whole number from 1 to 10080, which is one week")
    return int(text)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0], epilog=f"Exit codes: {SENT} sent, {FAILED} refused or failed, {USAGE} wrong use or settings, {WAITING} stored and sent later.")
    parser.add_argument("--settings", default=str(Path.home() / ".config/goreecloud-notify-sender/settings.json"))
    commands = parser.add_subparsers(dest="command", required=True)
    one = commands.add_parser("send", help="send one alert, and any that are waiting")
    one.add_argument("--topic", required=True, help="for example servers/backup")
    one.add_argument("--title", required=True)
    one.add_argument("--body", default="", help="more text, or - to read it from standard input")
    one.add_argument("--level", choices=LEVELS, default="info")
    one.add_argument("--repeat-after", type=minutes, metavar="MINUTES", help="skip it if the same topic, title and level were sent in the last MINUTES")
    two = commands.add_parser("failed", help="tell people that a service of this account failed")
    two.add_argument("unit", help="for example backup.service")
    two.add_argument("--topic", default="servers/failures")
    two.add_argument("--level", choices=LEVELS, default="warning")
    two.add_argument("--repeat-after", type=minutes, default=60, metavar="MINUTES", help="skip it if the same service failed in the last MINUTES (60)")
    commands.add_parser("send-waiting", help="send what could not be sent before")
    commands.add_parser("check", help="test the settings and the sign-in without sending anything")
    commands.add_parser("status", help="count what is waiting. Shows no alert text")
    args = parser.parse_args()

    def said(text):
        print(text, file=sys.stderr, flush=True)
    os.umask(0o077)
    try:
        settings = Settings(args.settings)
        return {"send": send, "failed": failed, "send-waiting": send_waiting, "check": check, "status": status}[args.command](args, settings, Waiting(settings.folder), said)
    except TryLater as error:
        said(f"{error}.")
        return WAITING if args.command != "check" else FAILED
    except Problem as error:
        said(f"{str(error)[0].upper()}{str(error)[1:]}.")
        return USAGE
    except OSError as error:
        said(f"The waiting folder cannot be used ({error.strerror}).")
        return FAILED


if __name__ == "__main__":
    sys.exit(main())
