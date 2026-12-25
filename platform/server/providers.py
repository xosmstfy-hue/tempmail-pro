"""Mail providers behind one API surface.

mail.tm is the provider the Android client talks to. When it publishes no active
domains (it does happen), the platform transparently serves Guerrilla Mail in the
same mail.tm JSON shape so the website, and any future app build pointed at this
API, keep working.

Guerrilla's public domains are widely blocklisted by signup forms, so Linshi is
served before it as a clean, address-as-mailbox provider. Linshi accepts any
local part on linshi.xyz, which keeps the Android flow (requested address is
also the address the app stores) unchanged.
"""
from __future__ import annotations

import base64
import hashlib
import json
import re
import secrets
import time
import urllib.parse
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
from typing import Any

import httpx

from . import config, db, domains as domain_service
from .multi import engine as multi_engine

GUERRILLA_API = "https://api.guerrillamail.com/ajax.php"
GUERRILLA_PREFIX = "guerrilla:"
CUSTOM_PREFIX = "custom:"
LINSHI_PREFIX = "linshi:"
LINSHI_API = "https://linshi.xyz"
LINSHI_DOMAINS = domain_service.normalize_all(["linshi.xyz"])
LINSHI_HEADERS = {
    "Accept": "application/json",
    "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/146 Safari/537.36",
}
# the Guerrilla API issues only this domain, whatever the caller asks for
GUERRILLA_DOMAINS = domain_service.normalize_all(config.MAIL_FALLBACK_DOMAINS)
AGENT = "TempMailPro/1.9.3 (web)"
CUSTOM_LOCAL_RE = re.compile(r"^[A-Za-z0-9._+-]{1,64}$")


class MailNotFound(Exception):
    """A message id that does not belong to the authenticated mailbox."""


def _domain_of(address: str) -> str | None:
    clean = (address or "").strip().lower()
    if clean.count("@") != 1:
        return None
    return domain_service.normalize(clean.split("@", 1)[1])


def _record_success(address: str) -> None:
    domain = _domain_of(address)
    if domain:
        try:
            db.record_domain_success(domain)
        except Exception:
            pass


def _record_failure(address: str, error: BaseException | str | None) -> None:
    domain = _domain_of(address)
    if domain:
        try:
            db.record_domain_failure(domain, str(error or "")[:240])
        except Exception:
            pass


# `primary` is the last good Mail.tm answer. A transient upstream failure must
# never erase domains that worked a minute ago.
_domain_cache: dict[str, Any] = {"at": 0.0, "primary": [], "error": None, "stale": False}
_CACHE_SECONDS = 300
_EMPTY_CACHE_SECONDS = 60


def _iso(timestamp: Any) -> str | None:
    try:
        value = int(timestamp)
    except (TypeError, ValueError):
        return None
    if value <= 0:
        return None
    return datetime.fromtimestamp(value, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _strip_html(html: str) -> str:
    text = re.sub(r"(?is)<(script|style).*?</\1>", " ", html or "")
    text = re.sub(r"(?s)<[^>]+>", " ", text)
    return re.sub(r"\s+", " ", text).strip()


def _sender(raw: str) -> dict[str, str]:
    raw = (raw or "").strip()
    match = re.match(r"^\s*(?:\"?([^\"<]+)\"?\s*)?<([^>]+)>\s*$", raw)
    if match:
        return {"name": (match.group(1) or "").strip(), "address": match.group(2).strip()}
    return {"name": "", "address": raw}


def token_for(sid: str) -> str:
    return f"{GUERRILLA_PREFIX}{sid}"


def token_secret(authorization: str | None) -> str | None:
    if not authorization or not authorization.lower().startswith("bearer "):
        return None
    token = authorization[7:].strip()
    if token.startswith(GUERRILLA_PREFIX):
        return token[len(GUERRILLA_PREFIX):]
    if token.startswith(CUSTOM_PREFIX):
        return token
    if token.startswith(LINSHI_PREFIX):
        return token
    if token.startswith(multi_engine.TOKEN_PREFIX):
        return token
    return None


def custom_domains() -> list[str]:
    return domain_service.normalize_all(config.custom_mail_domains())


def linshi_token(address: str) -> str:
    return f"{LINSHI_PREFIX}{address.strip().lower()}"


def _linshi_address(address: str) -> str | None:
    clean = (address or "").strip().lower()
    if clean.count("@") != 1:
        return None
    local, domain = clean.split("@", 1)
    if not CUSTOM_LOCAL_RE.fullmatch(local) or domain not in LINSHI_DOMAINS:
        return None
    return f"{local}@{domain}"


def _linshi_session(sid: str) -> str:
    if not sid.startswith(LINSHI_PREFIX):
        raise MailNotFound("unknown mailbox")
    address = sid[len(LINSHI_PREFIX):].strip().lower()
    if not _linshi_address(address):
        raise MailNotFound("unknown mailbox")
    return address


def _linshi_sender(raw: dict[str, Any]) -> dict[str, str]:
    items = raw.get("from")
    if isinstance(items, list):
        for item in items:
            if isinstance(item, dict) and item.get("address"):
                return {"name": str(item.get("name") or ""), "address": str(item["address"])}
    headers = raw.get("headers")
    value = headers.get("from") if isinstance(headers, dict) else ""
    return _sender(str(value or ""))


def _linshi_iso(raw: dict[str, Any]) -> str:
    headers = raw.get("headers")
    value = headers.get("date") if isinstance(headers, dict) else raw.get("date")
    try:
        if value:
            parsed = parsedate_to_datetime(str(value))
            if parsed.tzinfo is None:
                parsed = parsed.replace(tzinfo=timezone.utc)
            return parsed.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    except (TypeError, ValueError, OverflowError):
        pass
    # Linshi strips the Date header; the fetch time is the only timestamp it exposes.
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _linshi_message_id(raw: dict[str, Any]) -> str:
    connection = raw.get("connection")
    if isinstance(connection, dict) and connection.get("id"):
        return str(connection["id"])
    for key in ("id", "messageId", "message_id"):
        if raw.get(key):
            return str(raw[key])
    seed = json.dumps(
        {
            "headers": raw.get("headers"),
            "subject": raw.get("subject"),
            "text": raw.get("text"),
            "html": raw.get("html"),
        },
        ensure_ascii=False,
        sort_keys=True,
    )
    return hashlib.sha256(seed.encode("utf-8")).hexdigest()[:16]


def _linshi_text(raw: dict[str, Any]) -> str:
    text = str(raw.get("text") or "")
    if not text:
        text = _strip_html(str(raw.get("html") or ""))
    return text


def _linshi_summary(raw: dict[str, Any], address: str) -> dict[str, Any]:
    text = _linshi_text(raw)
    attachments = raw.get("attachments")
    return {
        "id": _linshi_message_id(raw),
        "from": _linshi_sender(raw),
        "to": [{"address": address}],
        "subject": str(raw.get("subject") or "(no subject)"),
        "intro": text[:180],
        "seen": False,
        "hasAttachments": isinstance(attachments, list) and bool(attachments),
        "size": len(text.encode("utf-8")),
        "createdAt": _linshi_iso(raw),
    }


def _linshi_attachment_bytes(item: dict[str, Any]) -> bytes:
    content = item.get("content")
    if isinstance(content, dict) and isinstance(content.get("data"), list):
        try:
            return bytes(content["data"])
        except (TypeError, ValueError):
            return b""
    if isinstance(content, str):
        try:
            return base64.b64decode(content)
        except (ValueError, TypeError):
            return b""
    return b""


def _linshi_detail(raw: dict[str, Any], address: str) -> dict[str, Any]:
    message_id = _linshi_message_id(raw)
    subject = str(raw.get("subject") or "(no subject)")
    text = _linshi_text(raw)
    html = str(raw.get("html") or "")
    attachments = raw.get("attachments")
    items = attachments if isinstance(attachments, list) else []
    return {
        "id": message_id,
        "from": _linshi_sender(raw),
        "to": [{"address": address}],
        "subject": subject,
        "createdAt": _linshi_iso(raw),
        "html": [html] if html else [],
        "text": text,
        "otp": extract_otp(f"{subject} {text}"),
        "hasAttachments": bool(items),
        "attachments": [
            {
                "id": f"{message_id}:{index}",
                "filename": item.get("fileName") or item.get("generatedFileName") or "attachment",
                "size": item.get("length") or len(_linshi_attachment_bytes(item)),
                "contentType": item.get("contentType"),
                "downloadUrl": (
                    f"{config.PUBLIC_BASE_URL}/api/v1/attachment?url="
                    + urllib.parse.quote(f"{LINSHI_PREFIX}{message_id}:{index}", safe="")
                ),
            }
            for index, item in enumerate(items)
            if isinstance(item, dict)
        ],
    }


async def _linshi_fetch(address: str) -> list[dict[str, Any]]:
    local = address.split("@", 1)[0]
    url = f"{LINSHI_API}/api/mails/{urllib.parse.quote(local, safe='')}"
    try:
        async with httpx.AsyncClient(timeout=config.MAIL_UPSTREAM_TIMEOUT) as client:
            response = await client.get(url, headers=LINSHI_HEADERS)
        response.raise_for_status()
        try:
            payload = response.json()
        except json.JSONDecodeError as exc:
            raise RuntimeError(f"linshi returned non-JSON: {response.text[:200]}") from exc
        if not isinstance(payload, list):
            raise RuntimeError("linshi returned an unexpected inbox payload")
        entries = [entry for entry in payload if isinstance(entry, dict)]
        _record_success(address)
        return entries
    except (httpx.HTTPError, RuntimeError) as exc:
        _record_failure(address, exc)
        raise


async def _linshi_find(address: str, message_id: str) -> dict[str, Any]:
    for raw in await _linshi_fetch(address):
        if _linshi_message_id(raw) == message_id:
            return raw
    raise MailNotFound("message not found")


def _custom_address(address: str) -> str | None:
    clean = (address or "").strip().lower()
    if clean.count("@") != 1:
        return None
    local, domain = clean.split("@", 1)
    if not CUSTOM_LOCAL_RE.fullmatch(local) or domain not in custom_domains():
        return None
    return f"{local}@{domain}"


def _custom_token(secret: str) -> str:
    return f"{CUSTOM_PREFIX}{secret}"


def _custom_session(sid: str) -> dict[str, Any] | None:
    if not sid.startswith(CUSTOM_PREFIX):
        return None
    return db.find_mail_session_by_secret(sid)


async def guerrilla(params: dict[str, Any]) -> Any:
    query = {"lang": "en", "agent": AGENT, **params}
    async with httpx.AsyncClient(timeout=config.MAIL_UPSTREAM_TIMEOUT) as client:
        response = await client.get(GUERRILLA_API, params=query)
    response.raise_for_status()
    try:
        return response.json()
    except json.JSONDecodeError as exc:
        raise RuntimeError(f"guerrilla returned non-JSON: {response.text[:200]}") from exc


async def mailtm_domains(force: bool = False) -> list[str]:
    now = time.time()
    ttl = _CACHE_SECONDS if _domain_cache["primary"] else _EMPTY_CACHE_SECONDS
    if not force and _domain_cache["at"] and now - _domain_cache["at"] < ttl:
        return list(_domain_cache["primary"])
    try:
        async with httpx.AsyncClient(timeout=config.MAIL_UPSTREAM_TIMEOUT) as client:
            response = await client.get(
                f"{config.MAIL_API_BASE}/domains",
                params={"page": 1},
                headers={"Accept": "application/json", "User-Agent": AGENT},
            )
        response.raise_for_status()
        payload = response.json()
        entries = payload if isinstance(payload, list) else payload.get("hydra:member", [])
        fetched = domain_service.normalize_all(
            entry.get("domain")
            for entry in entries
            if isinstance(entry, dict) and entry.get("isActive", True) and entry.get("domain")
        )
        error = None
    except (httpx.HTTPError, ValueError) as exc:
        fetched = []
        error = str(exc)[:200]
    if fetched:
        _domain_cache["primary"] = fetched
        _domain_cache["stale"] = False
    elif error:
        # Keep the last good answer; only mark it stale so callers can surface it.
        _domain_cache["stale"] = bool(_domain_cache["primary"])
    else:
        _domain_cache["primary"] = []
        _domain_cache["stale"] = False
    _domain_cache["at"] = now
    _domain_cache["error"] = error
    return list(_domain_cache["primary"])


async def domain_inventory(force: bool = False) -> dict[str, Any]:
    """One de-duplicated, health-ranked inventory for every client."""
    primary = await mailtm_domains(force=force)
    configured = domain_service.normalize_all(config.MAILTM_DOMAINS)
    custom = custom_domains()
    primary_domains = domain_service.normalize_all([*primary, *configured])
    multi = await multi_engine.domain_catalog(force=force)
    multi_domains = domain_service.normalize_all(item["domain"] for item in multi["items"])
    candidates = domain_service.normalize_all(
        [*custom, *LINSHI_DOMAINS, *multi_domains, *primary_domains, *GUERRILLA_DOMAINS]
    )
    await domain_service.check(candidates, force=force)
    multi_sources = {
        item["domain"]: item["provider"] for item in multi["items"] if item.get("domain")
    }
    sources = {}
    for domain in candidates:
        if domain in custom:
            sources[domain] = "custom"
        elif domain in LINSHI_DOMAINS:
            sources[domain] = "linshi"
        elif domain in multi_sources:
            sources[domain] = multi_sources[domain]
        elif domain in primary_domains:
            sources[domain] = "mail.tm"
        else:
            sources[domain] = "guerrilla"
    records = domain_service.records(candidates, sources)
    checked_at = time.time()
    active = [record for record in records if record["isActive"]]
    return {
        "domains": [record["domain"] for record in records],
        "records": records,
        "recommended": active[0]["domain"] if active else None,
        "primary": primary_domains,
        "custom": custom,
        "linshi": LINSHI_DOMAINS,
        "multi": multi["items"],
        "fallback": GUERRILLA_DOMAINS,
        "health": domain_service.summary(candidates),
        "error": _domain_cache["error"],
        "stale": bool(_domain_cache["stale"]),
        "checkedAt": _iso(checked_at),
    }


_linshi_probe: dict[str, Any] = {"at": 0.0, "payload": {}}


async def linshi_api_health(force: bool = False) -> dict[str, Any]:
    """Probe the Linshi inbox endpoint without creating a mailbox."""
    now = time.time()
    if not force and _linshi_probe["at"] and now - _linshi_probe["at"] < 60:
        return dict(_linshi_probe["payload"])
    started = time.monotonic()
    payload: dict[str, Any] = {
        "active": False,
        "status": "unreachable",
        "latencyMs": None,
        "error": None,
        "checkedAt": _iso(now),
    }
    try:
        async with httpx.AsyncClient(timeout=min(config.MAIL_UPSTREAM_TIMEOUT, 10)) as client:
            response = await client.get(f"{LINSHI_API}/api/mails/probe", headers=LINSHI_HEADERS)
        payload["latencyMs"] = round((time.monotonic() - started) * 1000)
        if response.status_code == 200 and isinstance(response.json(), list):
            payload.update(active=True, status="healthy")
        else:
            payload.update(status="degraded", error=f"HTTP {response.status_code}")
    except (httpx.HTTPError, ValueError) as exc:
        payload.update(error=str(exc)[:160], latencyMs=round((time.monotonic() - started) * 1000))
    _linshi_probe["at"] = now
    _linshi_probe["payload"] = payload
    return dict(payload)


async def provider_status(force: bool = False) -> dict[str, Any]:
    inventory = await domain_inventory(force=force)
    linshi_api = await linshi_api_health(force=force)
    by_source: dict[str, list[dict[str, Any]]] = {}
    for record in inventory["records"]:
        by_source.setdefault(record["source"], []).append(record)
    recommended = next((record for record in inventory["records"] if record["isActive"]), None)
    active_provider = recommended["source"] if recommended else "none"
    linshi_active = any(record["isActive"] for record in by_source.get("linshi", []))
    primary_active = any(record["isActive"] for record in by_source.get("mail.tm", []))
    custom_active = any(record["isActive"] for record in by_source.get("custom", []))
    return {
        "activeProvider": active_provider,
        "domains": inventory["domains"],
        "domainRecords": inventory["records"],
        "recommendedDomain": inventory["recommended"],
        "health": inventory["health"],
        "checkedAt": inventory["checkedAt"],
        "stale": inventory["stale"],
        "primary": {
            "base": config.MAIL_API_BASE,
            "domains": inventory["primary"],
            "active": primary_active,
            "error": inventory["error"],
            "checkedAt": _iso(_domain_cache["at"]),
            "configuredDomains": config.MAILTM_DOMAINS,
            "stale": inventory["stale"],
        },
        "custom": {
            "domains": inventory["custom"],
            "configured": bool(inventory["custom"]),
            "active": custom_active,
            "inboundUrl": f"{config.PUBLIC_BASE_URL}/api/v1/inbound",
        },
        "linshi": {
            "domains": inventory["linshi"],
            "active": linshi_active,
            "api": linshi_api,
        },
        "fallback": {"provider": "guerrilla", "domains": GUERRILLA_DOMAINS},
        "multi": inventory.get("multi", []),
        "capabilities": [
            "domains", "domain-detail", "domain-best", "domain-health",
            "domain-refresh", "domain-stats", "domain-quarantine",
            "accounts", "token", "messages", "message-detail", "message-delete",
            "message-seen", "attachments", "otp", "custom-domains", "clean-domains",
            "multi-provider", "provider-fallback", "provider-diagnostics",
            "provider-credentials", "provider-errors",
        ],
    }


async def provider_catalog(force: bool = False) -> dict[str, Any]:
    status = await provider_status(force=force)
    multi_providers = await multi_engine.provider_catalog()
    return {
        "activeProvider": status["activeProvider"],
        "recommendedDomain": status["recommendedDomain"],
        "providers": [
            {
                "id": "custom",
                "name": "Custom domains",
                "configured": status["custom"]["configured"],
                "domains": status["custom"]["domains"],
                "active": bool(status["custom"].get("active")),
            },
            {
                "id": "linshi",
                "name": "Linshi",
                "active": status["linshi"]["active"],
                "domains": status["linshi"]["domains"],
                "health": status["linshi"]["api"],
            },
            {
                "id": "mail.tm",
                "name": "Mail.tm",
                "active": bool(status["primary"]["active"]),
                "domains": status["primary"]["domains"],
                "health": {
                    "status": "healthy" if status["primary"]["active"] else "degraded",
                    "error": status["primary"]["error"],
                    "checkedAt": status["primary"]["checkedAt"],
                    "stale": status["primary"]["stale"],
                },
            },
            {
                "id": "guerrilla",
                "name": "Guerrilla Mail",
                "active": status["activeProvider"] == "guerrilla",
                "domains": status["fallback"]["domains"],
                "blocklisted": True,
            },
        ],
        "multiProviders": multi_providers,
        "domainMap": multi_engine.domain_provider_map(),
        "health": status["health"],
        "capabilities": status["capabilities"],
        "checkedAt": status["checkedAt"],
    }


async def best_domain(force: bool = False) -> dict[str, Any]:
    inventory = await domain_inventory(force=force)
    for record in inventory["records"]:
        if record["isActive"]:
            return {"domain": record["domain"], "record": record, "checkedAt": inventory["checkedAt"]}
    return {"domain": None, "record": None, "checkedAt": inventory["checkedAt"]}


async def domain_detail(name: str, force: bool = False) -> dict[str, Any] | None:
    domain = domain_service.normalize(name)
    if not domain:
        return None
    inventory = await domain_inventory(force=force)
    for record in inventory["records"]:
        if record["domain"] == domain:
            return {
                "domain": domain,
                "record": record,
                "recommended": inventory["recommended"] == domain,
                "checkedAt": inventory["checkedAt"],
            }
    return None


async def domain_health(force: bool = False) -> dict[str, Any]:
    inventory = await domain_inventory(force=force)
    recommended = next((record for record in inventory["records"] if record["isActive"]), None)
    active_provider = recommended["source"] if recommended else "none"
    return {
        "activeProvider": active_provider,
        "domains": inventory["records"],
        "recommendedDomain": inventory["recommended"],
        "summary": inventory["health"],
        "checkedAt": inventory["checkedAt"],
        "stale": inventory["stale"],
    }


async def available_domains() -> list[str]:
    inventory = await domain_inventory()
    return [record["domain"] for record in inventory["records"] if record["isActive"]]


async def _guerrilla_account(address: str) -> dict[str, str]:
    try:
        created = await guerrilla({"f": "get_email_address"})
        sid = created.get("sid_token")
        if not sid:
            raise RuntimeError("guerrilla did not return a session")
        local = address.split("@")[0]
        renamed_ok = False
        if re.fullmatch(r"[A-Za-z0-9._-]{3,24}", local):
            try:
                renamed = await guerrilla({"f": "set_email_user", "email_user": local, "sid_token": sid})
                if renamed.get("email_addr"):
                    created = renamed
                    renamed_ok = True
            except (httpx.HTTPError, RuntimeError):
                pass
        final = created.get("email_addr") or address
        requested_domain = address.split("@")[-1].lower()
        visible = f"{local}@{requested_domain}" if renamed_ok and requested_domain in GUERRILLA_DOMAINS else final
        # Save the requested alias first so message.to shows the address the user chose.
        db.save_mail_session(visible, "guerrilla", sid)
        if final.lower() != visible.lower():
            db.save_mail_session(final, "guerrilla", sid)
        _record_success(visible)
        return {"id": visible, "address": visible, "sid": sid}
    except (httpx.HTTPError, RuntimeError) as exc:
        _record_failure(address, exc)
        raise


def _new_custom_session(address: str) -> str:
    secret = _custom_token(secrets.token_urlsafe(24))
    db.save_mail_session(address, "custom", secret)
    return secret


async def _create_custom_account(address: str) -> dict[str, Any]:
    _new_custom_session(address)
    _record_success(address)
    return {"id": address, "address": address, "provider": "custom"}


def _create_linshi_account(address: str) -> dict[str, Any]:
    db.save_mail_session(address, "linshi", linshi_token(address))
    _record_success(address)
    return {"id": address, "address": address, "provider": "linshi"}


async def create_account(address: str, password: str) -> dict[str, Any]:
    custom = _custom_address(address)
    if custom:
        return await _create_custom_account(custom)
    return await multi_engine.create_account(address, password)


async def issue_token(address: str, password: str) -> dict[str, Any]:
    multi = multi_engine.issue_token(address)
    if multi:
        return multi
    custom = _custom_address(address)
    if custom:
        session = db.get_mail_session(custom)
        token = session["secret"] if session and session["provider"] == "custom" else _new_custom_session(custom)
        _record_success(custom)
        return {"id": custom, "token": token}
    linshi = _linshi_address(address)
    if linshi:
        session = db.get_mail_session(linshi)
        token = session["secret"] if session and session["provider"] == "linshi" else linshi_token(linshi)
        if not session:
            db.save_mail_session(linshi, "linshi", token)
        _record_success(linshi)
        return {"id": linshi, "token": token}
    session = db.get_mail_session(address)
    if session and session["provider"] == "guerrilla":
        _record_success(address)
        return {"id": address, "token": token_for(session["secret"])}
    domains = await mailtm_domains()
    if domains and address.split("@")[-1].lower() in domains:
        try:
            async with httpx.AsyncClient(timeout=config.MAIL_UPSTREAM_TIMEOUT) as client:
                response = await client.post(
                    f"{config.MAIL_API_BASE}/token",
                    json={"address": address, "password": password},
                    headers={"Accept": "application/json", "User-Agent": AGENT},
                )
            if response.status_code < 300:
                _record_success(address)
                return response.json()
            _record_failure(address, f"mail.tm HTTP {response.status_code}")
        except httpx.HTTPError as exc:
            _record_failure(address, exc)
            raise
    created = await _guerrilla_account(address)
    return {"id": created["address"], "token": token_for(created["sid"])}


def _flag(value: Any) -> bool:
    try:
        return int(value or 0) > 0
    except (TypeError, ValueError):
        return bool(value)


def extract_otp(text: str) -> str | None:
    """Return a verification code that sits next to a verification keyword."""
    cleaned = _strip_html(text)
    keywords = r"(?:verification|verify|code|otp|passcode|pin|confirm|رمز|كود|تحقق|تأكيد|подтвержд\w*|код)"
    match = re.search(
        rf"(?is){keywords}.{{0,40}}?(?=[0-9A-Za-z]{{4,8}}\b)(?=[0-9A-Za-z]*\d)([0-9A-Za-z]{{4,8}})",
        cleaned,
    )
    if not match:
        match = re.search(
            rf"(?is)\b(?=[0-9A-Za-z]{{4,8}}\b)(?=[0-9A-Za-z]*\d)"
            rf"([0-9A-Za-z]{{4,8}})(?=.{{0,20}}?{keywords})",
            cleaned,
        )
    if not match:
        return None
    candidate = match.group(1)
    return candidate if any(char.isdigit() for char in candidate) else None


def _summary(entry: dict[str, Any], address: str) -> dict[str, Any]:
    excerpt = entry.get("mail_excerpt") or ""
    return {
        "id": str(entry.get("mail_id")),
        "from": _sender(entry.get("mail_from", "")),
        "to": [{"address": address}],
        "subject": entry.get("mail_subject") or "(no subject)",
        "intro": excerpt[:180],
        "seen": _flag(entry.get("mail_read")),
        "hasAttachments": _flag(entry.get("att")),
        "size": len(excerpt),
        "createdAt": _iso(entry.get("mail_timestamp")),
    }


def _custom_row(sid: str, message_id: str) -> tuple[dict[str, Any], str]:
    session = _custom_session(sid)
    if not session:
        raise MailNotFound("unknown mailbox")
    try:
        numeric_id = int(message_id)
    except (TypeError, ValueError) as exc:
        raise MailNotFound("invalid message id") from exc
    row = db.get_custom_message(session["address"], numeric_id)
    if row is None:
        raise MailNotFound("message not found")
    return row, session["address"]


def _custom_attachments(row: dict[str, Any]) -> list[dict[str, Any]]:
    try:
        return json.loads(row.get("attachments") or "[]")
    except (TypeError, ValueError):
        return []


async def _custom_list(sid: str) -> list[dict[str, Any]]:
    session = _custom_session(sid)
    if not session:
        raise MailNotFound("unknown mailbox")
    address = session["address"]
    result = []
    for row in db.list_custom_messages(address):
        attachments = _custom_attachments(row)
        result.append(
            {
                "id": str(row["id"]),
                "from": _sender(row["sender"]),
                "to": [{"address": address}],
                "subject": row["subject"] or "(no subject)",
                "intro": row["intro"] or "",
                "seen": bool(row["seen"]),
                "hasAttachments": bool(attachments),
                "size": row["size_bytes"],
                "createdAt": row["created_at"],
            }
        )
    return result


async def list_messages(sid: str) -> list[dict[str, Any]]:
    if multi_engine.parse_token(sid):
        return await multi_engine.inbox(sid)
    if sid.startswith(CUSTOM_PREFIX):
        return await _custom_list(sid)
    if sid.startswith(LINSHI_PREFIX):
        address = _linshi_session(sid)
        hidden = db.hidden_message_ids(address)
        rows = await _linshi_fetch(address)
        return [
            _linshi_summary(raw, address)
            for raw in rows
            if _linshi_message_id(raw) not in hidden
        ]
    session = db.find_mail_session_by_secret(sid)
    address = session["address"] if session else ""
    try:
        payload = await guerrilla({"f": "get_email_list", "offset": 0, "limit": 20, "sid_token": sid})
    except (httpx.HTTPError, RuntimeError) as exc:
        _record_failure(address, exc)
        raise
    entries = payload.get("list", []) if isinstance(payload, dict) else []
    return [_summary(entry, address) for entry in entries]


async def message_detail(sid: str, message_id: str) -> dict[str, Any]:
    if multi_engine.parse_token(sid):
        return await multi_engine.message(sid, message_id)
    if sid.startswith(LINSHI_PREFIX):
        address = _linshi_session(sid)
        if message_id in db.hidden_message_ids(address):
            raise MailNotFound("message not found")
        return _linshi_detail(await _linshi_find(address, message_id), address)
    if sid.startswith(CUSTOM_PREFIX):
        row, address = _custom_row(sid, message_id)
        db.mark_custom_message_seen(address, int(row["id"]))
        attachments = _custom_attachments(row)
        return {
            "id": str(row["id"]),
            "from": _sender(row["sender"]),
            "to": [{"address": address}],
            "subject": row["subject"] or "(no subject)",
            "createdAt": row["created_at"],
            "html": [row["body_html"]] if row["body_html"] else [],
            "text": row["body_text"],
            "otp": extract_otp(f"{row['subject']} {row['body_text']}"),
            "hasAttachments": bool(attachments),
            "attachments": [
                {
                    "id": f"{row['id']}:{index}",
                    "filename": item.get("filename") or "attachment",
                    "size": item.get("size") or 0,
                    "contentType": item.get("contentType"),
                    "downloadUrl": (
                        f"{config.PUBLIC_BASE_URL}/api/v1/attachment?url="
                        + urllib.parse.quote(f"{CUSTOM_PREFIX}{row['id']}:{index}", safe="")
                    ),
                }
                for index, item in enumerate(attachments)
                if isinstance(item, dict)
            ],
        }
    session = db.find_mail_session_by_secret(sid)
    address = session["address"] if session else ""
    try:
        payload = await guerrilla({"f": "fetch_email", "email_id": message_id, "sid_token": sid})
    except (httpx.HTTPError, RuntimeError) as exc:
        _record_failure(address, exc)
        raise
    body = payload.get("mail_body") or ""
    attachments = payload.get("attachments") or []
    if not attachments and isinstance(payload.get("att_info"), list):
        attachments = [
            {
                "attachment_id": f"{payload.get('mail_id', message_id)}:{item.get('p') or index}",
                "filename": item.get("f") or "attachment",
                "content_type": item.get("t"),
            }
            for index, item in enumerate(payload["att_info"], start=1)
            if isinstance(item, dict)
        ]
    try:
        await guerrilla({"f": "mark_email_read", "email_id": message_id, "read": 1, "sid_token": sid})
    except (httpx.HTTPError, RuntimeError):
        pass
    return {
        "id": str(payload.get("mail_id", message_id)),
        "from": _sender(payload.get("mail_from", "")),
        "to": [{"address": address}],
        "subject": payload.get("mail_subject") or "(no subject)",
        "createdAt": _iso(payload.get("mail_timestamp")),
        "html": [body],
        "text": _strip_html(body),
        "otp": extract_otp(f"{payload.get('mail_subject', '')} {_strip_html(body)}"),
        "hasAttachments": bool(attachments),
        "attachments": [
            {
                "id": str(item.get("attachment_id") or item.get("id") or ""),
                "filename": item.get("filename") or "attachment",
                "size": item.get("size") or 0,
                "contentType": item.get("content_type"),
                "downloadUrl": (
                    f"{config.PUBLIC_BASE_URL}/api/v1/attachment?url="
                    + urllib.parse.quote(f"{GUERRILLA_PREFIX}{item.get('attachment_id') or item.get('id')}", safe="")
                ),
            }
            for item in attachments
            if isinstance(item, dict)
        ],
    }


async def mark_seen(sid: str, message_id: str) -> None:
    if multi_engine.parse_token(sid):
        await multi_engine.mark_seen(sid, message_id)
        return
    if sid.startswith(LINSHI_PREFIX):
        _linshi_session(sid)
        return
    if sid.startswith(CUSTOM_PREFIX):
        row, address = _custom_row(sid, message_id)
        db.mark_custom_message_seen(address, int(row["id"]))


async def delete_message(sid: str, message_id: str) -> None:
    if multi_engine.parse_token(sid):
        await multi_engine.delete_message(sid, message_id)
        return
    if sid.startswith(LINSHI_PREFIX):
        address = _linshi_session(sid)
        await _linshi_find(address, message_id)
        db.hide_message(address, message_id)
        return
    if sid.startswith(CUSTOM_PREFIX):
        row, address = _custom_row(sid, message_id)
        db.delete_custom_message(address, int(row["id"]))
        return
    await guerrilla({"f": "del_email", "sid_token": sid, "email_ids[]": message_id})


async def forget(sid: str) -> None:
    if multi_engine.parse_token(sid):
        await multi_engine.forget(sid)
        return
    if sid.startswith(LINSHI_PREFIX):
        address = _linshi_session(sid)
        db.clear_tombstones(address)
        db.delete_mail_session_by_secret(sid)
        return
    if sid.startswith(CUSTOM_PREFIX):
        session = _custom_session(sid)
        if session:
            db.delete_custom_messages(session["address"])
        db.delete_mail_session_by_secret(sid)
        return
    await guerrilla({"f": "forget_me", "sid_token": sid})
    db.delete_mail_session_by_secret(sid)


def custom_attachment(sid: str, attachment_id: str) -> tuple[bytes, str]:
    row, _ = _custom_row(sid, attachment_id.partition(":")[0])
    try:
        index = int(attachment_id.partition(":")[2])
        item = _custom_attachments(row)[index]
        content = base64.b64decode(item["contentB64"])
    except (ValueError, IndexError, KeyError, TypeError) as exc:
        raise MailNotFound("attachment not found") from exc
    return content, item.get("contentType") or "application/octet-stream"


async def linshi_attachment(sid: str, attachment_id: str) -> tuple[bytes, str]:
    address = _linshi_session(sid)
    message_id, _, index_text = attachment_id.partition(":")
    try:
        index = int(index_text)
    except (TypeError, ValueError) as exc:
        raise MailNotFound("attachment not found") from exc
    raw = await _linshi_find(address, message_id)
    attachments = raw.get("attachments")
    if not isinstance(attachments, list) or not 0 <= index < len(attachments):
        raise MailNotFound("attachment not found")
    item = attachments[index]
    if not isinstance(item, dict):
        raise MailNotFound("attachment not found")
    return _linshi_attachment_bytes(item), item.get("contentType") or "application/octet-stream"


async def attachment(sid: str, attachment_id: str) -> tuple[bytes, str]:
    mail_id, _, part = attachment_id.partition(":")
    params = {"f": "attachment", "attachment_id": mail_id, "sid_token": sid, "agent": AGENT}
    if part:
        params["part"] = part
    async with httpx.AsyncClient(timeout=config.MAIL_UPSTREAM_TIMEOUT) as client:
        response = await client.get(GUERRILLA_API, params=params)
    response.raise_for_status()
    if not response.content:
        raise RuntimeError("the provider does not expose this attachment through its API")
    return response.content, response.headers.get("content-type", "application/octet-stream")


async def passthrough(method: str, path: str, query: str, headers: dict[str, str], body: bytes) -> httpx.Response:
    url = f"{config.MAIL_API_BASE}/{path}"
    if query:
        url = f"{url}?{query}"
    async with httpx.AsyncClient(timeout=config.MAIL_UPSTREAM_TIMEOUT) as client:
        return await client.request(method, url, headers=headers, content=body or None)
