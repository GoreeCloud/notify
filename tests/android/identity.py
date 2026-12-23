"""Sets up a throwaway Identity Space for client tests. Never run it against a real Identity.

python3 identity.py ISSUER_BASE CA_FILE OUTPUT_FILE REDIRECT_URI   (administrator password on stdin)

The client records follow GoreeCloud Identity's generator, integrations/oidc/service_access.py. Two
fields differ and still need the founder's approval before any real registration: the phone's
callback uses the app's own address scheme (RFC 8252, section 7.1), and `offline_access` is
allowed, so that the phone stays signed in between uses.
"""
import json
import secrets
import ssl
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

base, ca, output, redirect = sys.argv[1:]
admin_password = sys.stdin.read().strip()
# This computer reaches the published port under another name than the phone does.
local = "https://localhost:" + base.rsplit(":", 1)[1]
assert base.startswith("https://10.0.2.2:"), "Only for the emulator fixture"
opener = urllib.request.build_opener(urllib.request.HTTPSHandler(context=ssl.create_default_context(cafile=ca)))
REALM, API, APP, PUBLISHER = "family", "notify-api", "notify-android", "fixture-publisher"
SCOPES = {"notify.events.publish": None, "notify.inbox.read": None, "notify.consents.manage": None, "notify.devices.use": None}


def call(method, path, body=None, token=None, form=None):
    headers = {"Accept": "application/json"}
    data = None
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
    elif body is not None:
        data, headers["Content-Type"] = json.dumps(body).encode(), "application/json"
    if token:
        headers["Authorization"] = "Bearer " + token
    try:
        with opener.open(urllib.request.Request(local + path, data=data, headers=headers, method=method), timeout=30) as response:
            text = response.read()
    except urllib.error.HTTPError as error:
        raise SystemExit(f"Identity fixture: {method} {path.split('?')[0]} answered {error.code}")
    return json.loads(text) if text else None


def token():
    return call("POST", "/realms/master/protocol/openid-connect/token",
                form={"grant_type": "password", "client_id": "admin-cli", "username": "admin", "password": admin_password})["access_token"]


def admin(method, path="", body=None):
    return call(method, "/admin/realms" + path, body, token())


def attributes(**more):
    return {"access.token.header.type.rfc9068": "true", "access.token.signed.response.alg": "RS256", **more}


def client_id_claim(name):
    return {"name": "client-id", "protocol": "openid-connect", "protocolMapper": "oidc-hardcoded-claim-mapper",
            "config": {"claim.name": "client_id", "claim.value": name, "jsonType.label": "String", "access.token.claim": "true",
                       "introspection.token.claim": "true", "id.token.claim": "false", "userinfo.token.claim": "false"}}


api_secret, publisher_secret, password = (secrets.token_urlsafe(32) for _ in range(3))
people = {"alex": password, "blair": secrets.token_urlsafe(32)}
admin("POST", "", {
    "realm": REALM, "enabled": True, "registrationAllowed": False, "revokeRefreshToken": True, "refreshTokenMaxReuse": 0})
# One by one: people who come with a new realm get no default roles, and staying signed in needs one of them.
for name, word in people.items():
    admin("POST", f"/{REALM}/users", {
        "username": name, "enabled": True, "email": name + "@example.invalid", "emailVerified": True, "firstName": name.title(),
        "lastName": "Fixture", "credentials": [{"type": "password", "value": word, "temporary": False}]})
closed = {"protocol": "openid-connect", "standardFlowEnabled": False, "directAccessGrantsEnabled": False, "implicitFlowEnabled": False,
          "serviceAccountsEnabled": False, "fullScopeAllowed": False, "webOrigins": [], "redirectUris": [], "enabled": True}
admin("POST", f"/{REALM}/clients", {**closed, "clientId": API, "publicClient": False, "secret": api_secret,
                                     "defaultClientScopes": [], "optionalClientScopes": []})
for scope in SCOPES:
    admin("POST", f"/{REALM}/client-scopes", {
        "name": scope, "protocol": "openid-connect", "attributes": {"include.in.token.scope": "true", "display.on.consent.screen": "true"},
        "protocolMappers": [{"name": API + "-audience", "protocol": "openid-connect", "protocolMapper": "oidc-audience-mapper", "config": {
            "included.client.audience": API, "access.token.claim": "true", "introspection.token.claim": "true", "id.token.claim": "false"}}]})
admin("POST", f"/{REALM}/clients", {
    **closed, "clientId": APP, "publicClient": True, "standardFlowEnabled": True, "redirectUris": [redirect],
    "defaultClientScopes": ["basic"],
    "optionalClientScopes": ["offline_access", "notify.inbox.read", "notify.consents.manage", "notify.devices.use"],
    # One minute instead of five, so that a short test renews the sign-in several times.
    "attributes": attributes(**{"pkce.code.challenge.method": "S256", "post.logout.redirect.uris": "-", "access.token.lifespan": "60"}),
    "protocolMappers": [client_id_claim(APP), {
        "name": "account-name", "protocol": "openid-connect", "protocolMapper": "oidc-usermodel-attribute-mapper",
        "config": {"user.attribute": "username", "claim.name": "preferred_username", "jsonType.label": "String", "id.token.claim": "true",
                   "access.token.claim": "false", "introspection.token.claim": "false", "userinfo.token.claim": "false"}}]})
admin("POST", f"/{REALM}/clients", {
    **closed, "clientId": PUBLISHER, "publicClient": False, "serviceAccountsEnabled": True, "secret": publisher_secret,
    "defaultClientScopes": ["basic"], "optionalClientScopes": ["notify.events.publish"],
    "attributes": attributes(**{"access.token.lifespan": "300"}), "protocolMappers": [client_id_claim(PUBLISHER)]})


def client(name):
    return admin("GET", f"/{REALM}/clients?clientId={name}")[0]["id"]


def person(name):
    return admin("GET", f"/{REALM}/users?exact=true&username={name}")[0]["id"]


Path(output).write_text(json.dumps({
    "issuer": f"{base}/realms/{REALM}", "apiSecret": api_secret, "app": APP, "publisher": PUBLISHER, "publisherSecret": publisher_secret,
    "username": "alex", "password": password, "otherUsername": "blair", "otherPassword": people["blair"],
    "owner": person("alex"), "publisherSubject": admin("GET", f"/{REALM}/clients/{client(PUBLISHER)}/service-account-user")["id"],
    "appRecord": client(APP), "adminPassword": admin_password}))
