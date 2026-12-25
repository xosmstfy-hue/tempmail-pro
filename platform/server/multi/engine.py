"""Smart multi-provider orchestration: domains, retries and fallback."""
from __future__ import annotations

import asyncio
import base64
import json
import secrets
import time
from datetime import datetime, timedelta, timezone
from typing import Any

from .. import config, db
from . import store
from .providers import (
    DropMailAdapter,
    GuerrillaAdapter,
    LinshiAdapter,
    MailSlurpAdapter,
    MailTmAdapter,
    MailsacAdapter,
    TempmEmailAdapter,
    TempFastMailAdapter,
    TempInboxToolAdapter,
    TempMailFishAdapter,
    TempMailLolAdapter,
    TempMailOrgAdapter,
    TempMailPlusAdapter,
    UnavailableAdapter,
    YelMailAdapter,
)
from .providers.base import Account, Adapter, Domain, Message, ProviderError

TOKEN_PREFIX = "mp."
_DOMAIN_CACHE: dict[str, Any] = {"at": 0.0, "items": [], "by_provider": {}}
_DOMAIN_TTL = 300
_ACTIVE_COOLDOWN = 45
# A provider that answers correctly but slowly is still usable; the app shows it
# as "slow" instead of "down" so the user is not pushed to switch needlessly.
SLOW_LATENCY_MS = 3000
ACTIVE_STATUSES = frozenset({"healthy", "slow"})


def _utc_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _cooldown_seconds(adapter: Adapter, error: ProviderError) -> int:
    if error.retry_after:
        return max(5, min(int(error.retry_after), 3600))
    if error.status == 429:
        return 120
    if error.status and error.status >= 500:
        return 90
    return _ACTIVE_COOLDOWN


ADAPTERS: list[Adapter] = [
    TempmEmailAdapter(),
    TempFastMailAdapter(),
    DropMailAdapter(),
    LinshiAdapter(),
    MailTmAdapter(),
    TempMailLolAdapter(),
    TempMailPlusAdapter(),
    TempInboxToolAdapter(),
    YelMailAdapter(),
    TempMailFishAdapter(),
    MailsacAdapter(),
    GuerrillaAdapter(),
    MailSlurpAdapter(),
    TempMailOrgAdapter(),
    UnavailableAdapter(
        id="tempify",
        name="Tempify",
        docs="https://tempify.org/api",
        reason=(
            "The public page documents only the base URL and x-api-key header; REST endpoint "
            "schemas are behind the Business dashboard. No verified path was activated."
        ),
        priority=95,
        requires_key=True,
    ),
    UnavailableAdapter(
        id="tmailor",
        name="Tmailor",
        docs="https://platform.tmailor.com/docs",
        reason=(
            "platform.tmailor.com/docs is behind a Cloudflare challenge and no public API "
            "base or schema could be verified, so no adapter is activated."
        ),
        priority=96,
        requires_key=True,
    ),
    UnavailableAdapter(
        id="tempsmail",
        name="TempsMail",
        docs="https://tempsmail.org/",
        reason="The public site documents a web inbox but no developer API or API base URL.",
        priority=97,
    ),
    UnavailableAdapter(
        id="ghostly",
        name="Ghostly Email",
        docs="https://docs.ghostly.email/v2/guides/quick-start",
        reason="docs.ghostly.email does not resolve (DNS failure); the documented API is unreachable.",
        priority=98,
    ),
]

_BY_ID = {adapter.id: adapter for adapter in ADAPTERS}


def adapters() -> list[Adapter]:
    return list(ADAPTERS)


def get_adapter(provider: str) -> Adapter | None:
    return _BY_ID.get(provider)


def secret_for(adapter: Adapter) -> str | None:
    return store.get_secret(adapter.id)


def wrap_token(provider: str, token: str) -> str:
    encoded = base64.urlsafe_b64encode(token.encode()).decode().rstrip("=")
    return f"{TOKEN_PREFIX}{provider}.{encoded}"


def parse_token(token: str) -> tuple[str, str] | None:
    if not token or not token.startswith(TOKEN_PREFIX):
        return None
    rest = token[len(TOKEN_PREFIX):]
    for adapter in ADAPTERS:
        prefix = f"{adapter.id}."
        if not rest.startswith(prefix):
            continue
        encoded = rest[len(prefix):]
        if not encoded:
            return None
        try:
            padding = "=" * (-len(encoded) % 4)
            raw = base64.urlsafe_b64decode(encoded + padding).decode()
        except (ValueError, UnicodeDecodeError):
            return None
        return adapter.id, raw
    return None


def _health_rows() -> dict[str, dict[str, Any]]:
    return db.provider_health_all()


def _cooldown_active(row: dict[str, Any]) -> bool:
    until = row.get("cooldown_until")
    if not until:
        return False
    try:
        return datetime.fromisoformat(str(until).replace(" ", "T") + "+00:00") > datetime.now(timezone.utc)
    except ValueError:
        return False


def _record_health(
    adapter: Adapter,
    status: str,
    *,
    latency_ms: int | None = None,
    error: ProviderError | Exception | None = None,
    detail: dict[str, Any] | None = None,
    cooldown: int | None = None,
) -> None:
    until = None
    if cooldown:
        until = (datetime.now(timezone.utc) + timedelta(seconds=cooldown)).strftime("%Y-%m-%d %H:%M:%S")
    http_status = getattr(error, "status", None)
    db.record_provider_health(
        adapter.id,
        status,
        http_status=http_status,
        latency_ms=latency_ms,
        error=str(error)[:300] if error else None,
        cooldown_until=until,
        detail=detail or {},
    )


def _record_event(adapter: Adapter, kind: str, error: Exception, *, permanent: bool | None = None) -> None:
    status = getattr(error, "status", None)
    is_permanent = bool(getattr(error, "permanent", False)) if permanent is None else permanent
    db.record_provider_event(
        adapter.id,
        kind,
        str(error)[:500],
        http_status=status,
        permanent=is_permanent,
    )


async def test_adapter(adapter: Adapter, *, create: bool = False) -> dict[str, Any]:
    started = time.monotonic()
    secret = secret_for(adapter)
    result: dict[str, Any] = {
        "provider": adapter.id,
        "name": adapter.name,
        "configured": adapter.configured(secret),
        "requiresKey": adapter.requires_key,
        "available": adapter.available,
        "status": "unavailable" if not adapter.available else "unchecked",
        "capabilities": sorted(adapter.capabilities),
    }
    if not adapter.available:
        result["error"] = adapter.unavailable_reason
        return result
    if adapter.requires_key and not secret:
        result.update(status="needs-key", error=f"{adapter.key_label} is not configured")
        return result
    try:
        health = await adapter.health(secret)
        result["health"] = health
        result["status"] = "healthy"
        try:
            domains = await adapter.domains(secret)
            result["domains"] = len(domains)
            db.replace_provider_domains(adapter.id, [item.domain for item in domains if item.active])
        except ProviderError:
            result["domains"] = 0
        if create:
            account = await adapter.create(secret)
            result["createdAddress"] = account.address
            result["createTest"] = True
            try:
                messages = await adapter.inbox(secret, account.token)
                result["inboxTest"] = len(messages)
            except ProviderError as exc:
                result["inboxTest"] = f"failed: {exc}"
            try:
                await adapter.delete_account(secret, account.token)
                result["cleanup"] = True
            except ProviderError:
                result["cleanup"] = False
        latency = round((time.monotonic() - started) * 1000)
        result["latencyMs"] = latency
        health_status = str((health or {}).get("status") or "").lower()
        limited = health_status in {"degraded", "unavailable"}
        status = "slow" if latency >= SLOW_LATENCY_MS or limited else "healthy"
        result["status"] = status
        _record_health(adapter, status, latency_ms=latency, detail={"domains": result.get("domains", 0)})
    except ProviderError as exc:
        latency = round((time.monotonic() - started) * 1000)
        result.update(status="unhealthy", error=str(exc), httpStatus=exc.status, latencyMs=latency)
        _record_event(adapter, "health", exc)
        _record_health(adapter, "unhealthy", latency_ms=latency, error=exc, cooldown=_cooldown_seconds(adapter, exc))
    except Exception as exc:  # defensive: an adapter bug must not kill diagnostics
        latency = round((time.monotonic() - started) * 1000)
        result.update(status="error", error=str(exc), latencyMs=latency)
        _record_event(adapter, "health", exc, permanent=False)
        _record_health(adapter, "error", latency_ms=latency, error=exc)
    result["checkedAt"] = _utc_now()
    return result


async def diagnostics(provider: str | None = None, *, create: bool = False) -> dict[str, Any]:
    selected = [get_adapter(provider)] if provider else adapters()
    selected = [item for item in selected if item is not None]
    if provider and not selected:
        raise ProviderError("unknown provider", status=404, permanent=True)
    results = await asyncio.gather(*(test_adapter(item, create=create) for item in selected))
    return {
        "providers": results,
        "checkedAt": _utc_now(),
        "healthy": sum(1 for item in results if item.get("status") in ACTIVE_STATUSES),
        "slow": sum(1 for item in results if item.get("status") == "slow"),
        "down": sum(1 for item in results if item.get("status") in {"unhealthy", "error"}),
        "total": len(results),
    }


async def domain_catalog(force: bool = False) -> dict[str, Any]:
    now = time.time()
    if not force and _DOMAIN_CACHE["at"] and now - _DOMAIN_CACHE["at"] < _DOMAIN_TTL:
        return {
            "items": list(_DOMAIN_CACHE["items"]),
            "byProvider": {key: list(value) for key, value in _DOMAIN_CACHE["by_provider"].items()},
            "checkedAt": _DOMAIN_CACHE.get("checked_at"),
            "cached": True,
        }
    items: list[dict[str, Any]] = []
    by_provider: dict[str, list[str]] = {}
    seen: set[str] = set()
    for adapter in adapters():
        if not adapter.available or not store.is_enabled(adapter.id):
            continue
        secret = secret_for(adapter)
        if adapter.requires_key and not secret:
            continue
        try:
            domains = await adapter.domains(secret)
        except ProviderError as exc:
            _record_event(adapter, "domains", exc)
            _record_health(adapter, "unhealthy", error=exc, cooldown=_cooldown_seconds(adapter, exc))
            continue
        except Exception as exc:
            _record_event(adapter, "domains", exc)
            domains = [Domain(item, adapter.id) for item in adapter.known_domains]
        by_provider[adapter.id] = []
        for domain in domains:
            if not domain.active:
                continue
            by_provider[adapter.id].append(domain.domain)
            if domain.domain in seen:
                continue
            seen.add(domain.domain)
            items.append(
                {
                    "domain": domain.domain,
                    "provider": adapter.id,
                    "active": domain.active,
                    "selectable": domain.selectable,
                }
            )
        db.replace_provider_domains(adapter.id, by_provider[adapter.id])
    _DOMAIN_CACHE.update(
        at=now,
        items=items,
        by_provider=by_provider,
        checked_at=_utc_now(),
    )
    return {"items": items, "byProvider": by_provider, "checkedAt": _utc_now(), "cached": False}


async def provider_catalog() -> list[dict[str, Any]]:
    health = _health_rows()
    credentials = store.credential_rows()
    domains = db.provider_domains_all()
    result = []
    for adapter in adapters():
        secret = secret_for(adapter)
        row = health.get(adapter.id) or {}
        info = adapter.info(secret)
        credential = credentials.get(adapter.id) or {}
        info.update(
            enabled=bool(credential.get("enabled", True)),
            status=row.get("status") or ("unavailable" if not adapter.available else "unchecked"),
            active=bool(
                adapter.available
                and store.is_enabled(adapter.id)
                and adapter.configured(secret)
                and row.get("status") in ACTIVE_STATUSES
            ),
            error=row.get("error"),
            latencyMs=row.get("latency_ms"),
            lastChecked=row.get("last_checked"),
            lastSuccess=row.get("last_success"),
            lastErrorAt=row.get("last_error_at"),
            cooldownUntil=row.get("cooldown_until"),
            domains=[item["domain"] for item in domains.get(adapter.id, [])],
            maskedKey=(credentials.get(adapter.id) or {}).get("masked"),
        )
        result.append(info)
    return result


def _matching_adapters(address: str | None, provider: str | None) -> list[Adapter]:
    ordered = sorted((item for item in adapters() if store.is_enabled(item.id)), key=lambda item: item.priority)
    if provider:
        selected = get_adapter(provider)
        if selected is None:
            raise ProviderError("unknown provider", status=404, permanent=True)
        if not store.is_enabled(provider):
            raise ProviderError("provider is disabled", status=409, permanent=True)
        return [selected]
    if not address or "@" not in address:
        return ordered
    domain = address.split("@")[-1].lower()
    exact: list[Adapter] = []
    # A provider declares the domains it is known to hand out; this routes a
    # requested address to it even before its live domain list has been cached.
    for adapter in ordered:
        if domain in {item.lower() for item in adapter.known_domains} and adapter not in exact:
            exact.append(adapter)
    for provider_id, rows in db.provider_domains_all().items():
        if any(str(row.get("domain") or "").lower() == domain for row in rows):
            adapter = get_adapter(provider_id)
            if adapter and adapter not in exact and store.is_enabled(adapter.id):
                exact.append(adapter)
    if domain == "linshi.xyz" and store.is_enabled("linshi"):
        adapter = get_adapter("linshi")
        if adapter and adapter not in exact:
            exact.insert(0, adapter)
    if domain == "tempm.email" and store.is_enabled("tempm.email"):
        adapter = get_adapter("tempm.email")
        if adapter and adapter not in exact:
            exact.insert(0, adapter)
    rest = [adapter for adapter in ordered if adapter not in exact]
    return [*exact, *rest]


def domain_provider_map() -> dict[str, str]:
    """The static domain -> provider table, used by clients and the app."""
    result: dict[str, str] = {}
    for adapter in adapters():
        for domain in adapter.known_domains:
            result.setdefault(domain.lower(), adapter.id)
    for provider_id, rows in db.provider_domains_all().items():
        for row in rows:
            domain = str(row.get("domain") or "").lower()
            if domain:
                result.setdefault(domain, provider_id)
    return result


def _random_local() -> str:
    return f"u{secrets.token_hex(5)}"


async def create_account(
    address: str,
    password: str,
    *,
    provider: str | None = None,
    allow_fallback: bool = True,
) -> dict[str, Any]:
    requested = (address or "").strip().lower()
    local = requested.split("@")[0] if "@" in requested else None
    domain = requested.split("@")[-1] if "@" in requested else None
    failures: list[dict[str, Any]] = []
    candidates = _matching_adapters(requested or None, provider)
    if not allow_fallback:
        candidates = candidates[:1]
    for adapter in candidates:
        secret = secret_for(adapter)
        if not adapter.available:
            failures.append({"provider": adapter.id, "error": adapter.unavailable_reason, "permanent": True})
            continue
        if adapter.requires_key and not secret:
            failures.append({"provider": adapter.id, "error": f"{adapter.key_label} is not configured", "permanent": True})
            continue
        health = _health_rows().get(adapter.id) or {}
        if _cooldown_active(health):
            failures.append({"provider": adapter.id, "error": "provider is cooling down after a failure", "permanent": False})
            continue
        domains: list[Domain] = []
        try:
            domains = await adapter.domains(secret)
        except ProviderError as exc:
            _record_event(adapter, "domains", exc)
            _record_health(adapter, "unhealthy", error=exc, cooldown=_cooldown_seconds(adapter, exc))
            failures.append({"provider": adapter.id, "error": str(exc), "status": exc.status, "permanent": exc.permanent})
            if exc.permanent:
                continue
        except Exception as exc:
            _record_event(adapter, "domains", exc)
            failures.append({"provider": adapter.id, "error": str(exc), "permanent": False})
            continue
        domain_names = [item.domain for item in domains if item.active]
        if domain and domain_names and domain not in domain_names:
            if not allow_fallback:
                failures.append({"provider": adapter.id, "error": f"domain {domain} is not offered by this provider", "permanent": False})
                continue
            failures.append({"provider": adapter.id, "error": f"domain {domain} is not offered; using a fallback domain", "permanent": False})
        if domain_names:
            choices = [domain] if domain in domain_names else []
            choices += [item for item in domain_names if item not in choices]
        else:
            # Providers such as Temp Fast Mail allocate their own domain and
            # ignore a requested one, so let the adapter choose.
            choices = [None]
        attempts = 0
        for chosen_domain in choices[:4]:
            for name_attempt in range(3):
                attempts += 1
                chosen_local = local if attempts == 1 and local else _random_local()
                try:
                    account = await adapter.create(
                        secret,
                        address=f"{chosen_local}@{chosen_domain}" if chosen_domain else None,
                        domain=chosen_domain or None,
                        local=chosen_local,
                        password=password,
                    )
                    if not account.address:
                        raise ProviderError("provider returned no address", provider=adapter.id, retryable=True)
                    wrapper = wrap_token(adapter.id, account.token)
                    db.save_mail_session(account.address, f"mp:{adapter.id}", wrapper)
                    db.record_domain_success(account.address.split("@")[-1].lower())
                    _record_health(adapter, "healthy", detail={"lastAddress": account.address})
                    return {
                        "id": account.address,
                        "address": account.address,
                        "provider": adapter.id,
                        "requestedAddress": requested or None,
                        "fallback": bool(requested and requested != account.address.lower()),
                        "expiresAt": account.expires_at,
                        "warnings": (
                            ["تم إنشاء عنوان مختلف لأن العنوان المطلوب لم يكن متاحًا."]
                            if requested and requested != account.address.lower()
                            else []
                        ),
                        "attempts": attempts,
                        "failures": failures,
                    }
                except ProviderError as exc:
                    _record_event(adapter, "create", exc)
                    _record_health(adapter, "unhealthy", error=exc, cooldown=_cooldown_seconds(adapter, exc))
                    failures.append(
                        {
                            "provider": adapter.id,
                            "domain": chosen_domain,
                            "error": str(exc),
                            "status": exc.status,
                            "permanent": exc.permanent,
                            "retryable": exc.retryable,
                        }
                    )
                    if exc.permanent:
                        break
                    if exc.retryable:
                        await asyncio.sleep(min(1.5, 0.25 * (2 ** (name_attempt - 1))))
                    continue
                except Exception as exc:
                    _record_event(adapter, "create", exc)
                    failures.append({"provider": adapter.id, "error": str(exc), "permanent": False})
                    continue
            else:
                continue
            break
    raise ProviderError(
        "could not create a mailbox with any configured provider",
        status=503,
        permanent=False,
        code="all_providers_failed",
    )


def issue_token(address: str) -> dict[str, Any] | None:
    session = db.get_mail_session((address or "").strip().lower())
    if not session:
        return None
    provider = str(session.get("provider") or "")
    if not provider.startswith("mp:"):
        return None
    return {
        "id": session["address"],
        "token": session["secret"],
        "provider": provider[3:],
    }


async def inbox(token: str) -> list[dict[str, Any]]:
    parsed = parse_token(token)
    if not parsed:
        raise ProviderError("unknown multi-provider token", status=401, permanent=True)
    provider, raw = parsed
    adapter = get_adapter(provider)
    if adapter is None:
        raise ProviderError("unknown provider", status=404, permanent=True)
    secret = secret_for(adapter)
    started = time.monotonic()
    try:
        messages = await adapter.inbox(secret, raw)
        _record_health(adapter, "healthy", latency_ms=round((time.monotonic() - started) * 1000))
        return [message.summary() for message in messages]
    except ProviderError as exc:
        _record_event(adapter, "inbox", exc)
        _record_health(adapter, "unhealthy", error=exc, cooldown=_cooldown_seconds(adapter, exc))
        raise
    except Exception as exc:
        _record_event(adapter, "inbox", exc)
        raise ProviderError(f"{provider} inbox failed: {exc}", provider=provider, retryable=True) from exc


async def message(token: str, message_id: str) -> dict[str, Any]:
    parsed = parse_token(token)
    if not parsed:
        raise ProviderError("unknown multi-provider token", status=401, permanent=True)
    provider, raw = parsed
    adapter = get_adapter(provider)
    if adapter is None:
        raise ProviderError("unknown provider", status=404, permanent=True)
    try:
        item = await adapter.message(secret_for(adapter), raw, message_id)
        return item.detail()
    except ProviderError as exc:
        _record_event(adapter, "message", exc)
        raise


async def mark_seen(token: str, message_id: str) -> None:
    parsed = parse_token(token)
    if not parsed:
        return
    provider, raw = parsed
    adapter = get_adapter(provider)
    if adapter:
        await adapter.mark_seen(secret_for(adapter), raw, message_id)


async def delete_message(token: str, message_id: str) -> None:
    parsed = parse_token(token)
    if not parsed:
        raise ProviderError("unknown multi-provider token", status=401, permanent=True)
    provider, raw = parsed
    adapter = get_adapter(provider)
    if adapter is None:
        raise ProviderError("unknown provider", status=404, permanent=True)
    await adapter.delete_message(secret_for(adapter), raw, message_id)


async def forget(token: str) -> None:
    parsed = parse_token(token)
    if not parsed:
        return
    provider, raw = parsed
    adapter = get_adapter(provider)
    if adapter:
        try:
            await adapter.delete_account(secret_for(adapter), raw)
        except ProviderError:
            pass
    db.delete_mail_session_by_secret(token)


async def health_monitor() -> None:
    """Re-check providers periodically and let healthy ones come back."""
    while True:
        try:
            await diagnostics(create=False)
        except Exception as exc:  # pragma: no cover - defensive background loop
            print(f"[providers] health monitor error: {exc}")
        await asyncio.sleep(600)


async def provider_events(limit: int = 100, provider: str | None = None) -> list[dict[str, Any]]:
    return db.provider_events(limit=limit, provider=provider)


async def save_key(provider: str, key: str) -> dict[str, Any]:
    adapter = get_adapter(provider)
    if adapter is None:
        raise ProviderError("unknown provider", status=404, permanent=True)
    if not key.strip():
        raise ProviderError("API key is empty", status=422, permanent=True)
    store.save_secret(provider, key.strip())
    result = await test_adapter(adapter, create=False)
    return {"provider": provider, "maskedKey": store.masked_secret(provider), "test": result}


def remove_key(provider: str) -> int:
    return store.delete_secret(provider)
