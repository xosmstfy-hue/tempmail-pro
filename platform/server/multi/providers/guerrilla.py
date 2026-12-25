"""Provider adapter (split from the former monolithic adapters module)."""
from __future__ import annotations

import base64
import hashlib
import json
import re
import secrets
import urllib.parse
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
from typing import Any

import httpx

from ... import config, db
from .base import Account, Adapter, Domain, MailProvider, Message, ProviderError
from .common import USER_AGENT, _error, _html_text, _iso, _message_id, _sender
from .http import HttpAdapter, HttpMailProvider


class GuerrillaAdapter(HttpAdapter):
    id = "guerrilla"
    name = "Guerrilla Mail"
    docs = "https://www.guerrillamail.com/GuerrillaMailAPI.html"
    base = "https://api.guerrillamail.com/ajax.php"
    priority = 80
    capabilities = frozenset({"domains", "create", "token", "inbox", "message", "mark-seen", "delete-message", "delete-account"})
    known_domains = tuple(config.MAIL_FALLBACK_DOMAINS)

    def _domains(self) -> list[str]:
        return [item.strip().lower() for item in config.MAIL_FALLBACK_DOMAINS if item.strip()]

    async def _ajax(self, params: dict[str, Any]) -> Any:
        response = await self._request(
            "GET", self.base, params={"lang": "en", "agent": USER_AGENT, **params}
        )
        try:
            payload = response.json()
        except ValueError as exc:
            # Some actions (mark_email_read) answer 200 with an empty HTML body.
            # That is not a transport failure, but it must not crash the caller.
            raise ProviderError(
                f"{self.id} returned a non-JSON answer for {params.get('f')}",
                provider=self.id,
                status=response.status_code,
                code="non_json",
                retryable=False,
            ) from exc
        return payload

    async def health(self, secret: str | None) -> dict[str, Any]:
        await self._ajax({"f": "get_email_list", "offset": 0, "limit": 1, "sid_token": "000000"})
        return {"status": "healthy"}

    async def domains(self, secret: str | None) -> list[Domain]:
        return [Domain(domain, self.id) for domain in self._domains()]

    async def create(self, secret, *, address=None, domain=None, local=None, password=None) -> Account:
        payload = await self._ajax({"f": "get_email_address"})
        sid = str(payload.get("sid_token") or "")
        chosen_local = (local or (address.split("@")[0] if address and "@" in address else "")).lower()
        final = str(payload.get("email_addr") or "")
        if chosen_local and re.fullmatch(r"[A-Za-z0-9._-]{3,24}", chosen_local):
            try:
                renamed = await self._ajax({"f": "set_email_user", "email_user": chosen_local, "sid_token": sid})
                final = str(renamed.get("email_addr") or final)
            except ProviderError:
                pass
        return Account(
            address=final,
            token=sid,
            provider=self.id,
            requested_address=address,
            fallback=bool(address and final.lower() != address.lower()),
        )

    async def inbox(self, secret, token) -> list[Message]:
        payload = await self._ajax({"f": "get_email_list", "offset": 0, "limit": 50, "sid_token": token})
        result = []
        for item in payload.get("list", []) if isinstance(payload, dict) else []:
            if not isinstance(item, dict):
                continue
            name, address = _sender(item.get("mail_from"))
            result.append(
                Message(
                    id=str(item.get("mail_id")),
                    provider=self.id,
                    sender_name=name,
                    sender_address=address,
                    recipient="",
                    subject=str(item.get("mail_subject") or "(no subject)"),
                    intro=str(item.get("mail_excerpt") or ""),
                    text=str(item.get("mail_excerpt") or ""),
                    html="",
                    created_at=_iso(item.get("mail_timestamp")),
                    seen=str(item.get("mail_read") or "0") not in {"0", "false", "False"},
                )
            )
        return result

    async def message(self, secret, token, message_id) -> Message:
        payload = await self._ajax({"f": "fetch_email", "email_id": message_id, "sid_token": token})
        html = str(payload.get("mail_body") or "")
        name, address = _sender(payload.get("mail_from"))
        try:
            await self._ajax({"f": "mark_email_read", "email_id": message_id, "read": 1, "sid_token": token})
        except ProviderError:
            pass
        return Message(
            id=str(payload.get("mail_id") or message_id),
            provider=self.id,
            sender_name=name,
            sender_address=address,
            recipient="",
            subject=str(payload.get("mail_subject") or "(no subject)"),
            intro="",
            text=_html_text(html),
            html=html,
            created_at=_iso(payload.get("mail_timestamp")),
        )

    async def mark_seen(self, secret, token, message_id) -> None:
        try:
            await self._ajax({"f": "mark_email_read", "email_id": message_id, "read": 1, "sid_token": token})
        except ProviderError:
            # Marking read is cosmetic; never fail the inbox read because of it.
            return None

    async def delete_message(self, secret, token, message_id) -> None:
        await self._ajax({"f": "del_email", "sid_token": token, "email_ids[]": message_id})

    async def delete_account(self, secret, token) -> None:
        await self._ajax({"f": "forget_me", "sid_token": token})
