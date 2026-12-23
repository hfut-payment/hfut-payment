"""Transport adapter for an authorized HTTPS gateway. Never hosts or signs campus requests.

The operator must supply its own approved provider object. It verifies the user's session and
the actual account/recipient, enforces one-use orders, and returns authoritative results.
No HTTP listener, credential database or live payment provider is installed by this module.
"""
import json
import re
import uuid

if __package__:
    from .huixin_grant import verify
else:
    from huixin_grant import verify

_TERMS = {"account", "target", "service", "item", "cents"}
_FIELDS = {"order": _TERMS, "keyboard": {"orderid", "item"},
           "settle": _TERMS | {"orderid", "keyboardId", "mappedPassword"}}
_TARGETS = {"414": ("electric", r"300(?:10|[1-9])[0-9]{3}[12][12]"),
            "417": ("network", r"current"), "445": ("water", r"[0-9]{11}")}
_ID = re.compile(r"[a-zA-Z0-9_-]{1,100}")


def _require(ok):
    if not ok:
        raise ValueError("Invalid checkout message.")


def _unique(pairs):
    obj = dict(pairs)
    _require(len(obj) == len(pairs))
    return obj


def _identifier(value):
    return isinstance(value, str) and _ID.fullmatch(value) and value.lower() != "null"


def _selection(row):
    _require(_identifier(row.get("account")) and row.get("item") in _TARGETS)
    service, target = _TARGETS[row["item"]]
    _require(row.get("service") == service and isinstance(row.get("target"), str)
             and re.fullmatch(target, row["target"]))
    _require(type(row.get("cents")) is int and 1 <= row["cents"] <= 99900)


def _validate(step, data):
    _require(step in _FIELDS and isinstance(data, dict) and set(data) == _FIELDS[step])
    _require(data["item"] in _TARGETS)
    if step != "keyboard":
        _selection(data)
    if step != "order":
        _require(_identifier(data["orderid"]))
    if step == "settle":
        _require(_identifier(data["keyboardId"]) and isinstance(data["mappedPassword"], str)
                 and re.fullmatch(r"[0-9]{6}", data["mappedPassword"]))


def _reply(step, requested, actual):
    # Echo no input fields as payment evidence. The provider must report them independently.
    _require(isinstance(actual, dict) and _identifier(actual.get("orderid")))
    _require(actual.get("item") == requested["item"])
    if step != "order":
        _require(actual["orderid"] == requested["orderid"])
    if step == "keyboard":
        keyboard = actual.get("passwordMap")
        _require(isinstance(keyboard, dict) and len(keyboard) == 1)
        nonce, mapping = next(iter(keyboard.items()))
        _require(_identifier(nonce) and isinstance(mapping, str) and sorted(mapping) == list("0123456789"))
        return {k: actual[k] for k in ("orderid", "item", "passwordMap")}
    _selection(actual)
    _require(all(requested[k] == actual[k] for k in _TERMS))
    fields = _TERMS | {"orderid"}
    if step == "settle":
        _require(actual.get("paid") is True and actual.get("state") == "SETTLED")
        fields |= {"paid", "state"}
    return {k: actual[k] for k in fields}


def dispatch(*, authorization, session, body, key, url, version, provider):
    """Call only from the approved TLS POST endpoint. Returns (HTTP status, JSON object).

    The caller enforces TLS, request limits, abuse controls and redacted logging. key, url and
    version are trusted deployment configuration, never values supplied by the HTTP request.
    provider must authorize the session and deduplicate the operation BEFORE any side effect.
    """
    failure = {"success": False}
    try:
        _require(isinstance(authorization, str) and authorization.startswith("Bearer "))
        claims = verify(authorization[7:], key, url, version)
        _require(isinstance(session, str) and re.fullmatch(r"[!-~]{1,8192}", session))
    except (TypeError, KeyError, ValueError):
        return 401, failure
    try:
        _require(isinstance(body, bytes) and 0 < len(body) <= 24576)
        request = json.loads(body.decode("utf-8"), object_pairs_hook=_unique)
        _require(isinstance(request, dict) and set(request) == {"operation", "requestId", "data"})
        rid = request["requestId"]
        _require(isinstance(rid, str) and str(uuid.UUID(rid, version=4)) == rid)
        step = request["operation"]
        data = request["data"]
        _validate(step, data)
    except (KeyError, TypeError, ValueError, RecursionError):
        return 400, failure
    if provider is None:
        return 503, failure
    try:
        handler = {"order": provider.order, "keyboard": provider.keyboard, "settle": provider.settle}[step]
        actual = handler(session=session, build_id=claims["jti"], request_id=rid, data=dict(data))
        result = _reply(step, data, actual)
        return 200, dict(success=True, requestId=rid, operation=step, data=result)
    except Exception:
        # Never retry or convert an acknowledgement, transport failure or partial result to paid.
        return 502, failure
