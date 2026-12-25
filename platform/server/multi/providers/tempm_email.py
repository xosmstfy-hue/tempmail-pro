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


class TempmEmailAdapter(HttpAdapter):
    id = "tempm.email"
    name = "tempm.email"
    docs = "https://tempm.email/en/api/"
    base = "https://api.tempm.email/v1"
    priority = 10
    capabilities = frozenset({"domains", "create", "inbox", "message", "mark-seen", "delete-account", "sse"})
    known_domains = ("tempm.email",)

    async def health(self, secret: str | None) -> dict[str, Any]:
        response = await self._request("GET", self._url("/domains"))
        items = response.json().get("items", [])
        return {"status": "healthy", "domains": len(items)}

    async def domains(self, secret: str | None) -> list[Domain]:
        payload = (await self._request("GET", self._url("/domains"))).json()
        return [
            Domain(str(item["domain"]).lower(), self.id, bool(item.get("active", True)))
            for item in payload.get("items", [])
            if isinstance(item, dict) and item.get("domain")
        ]

    async def create(self, secret, *, address=None, domain=None, local=None, password=None) -> Account:
        available = [item.domain for item in await self.domains(secret) if item.active]
        if not available:
            raise ProviderError("tempm.email has no active domain", provider=self.id, retryable=True)
        chosen_domain = (domain or (address.split("@")[-1] if address and "@" in address else None) or available[0]).lower()
        if chosen_domain not in available:
            chosen_domain = available[0]
        chosen_local = (local or (address.split("@")[0] if address and "@" in address else None) or secrets.token_hex(6)).lower()
        chosen_local = re.sub(r"[^a-z0-9._-]", "", chosen_local)[:64] or secrets.token_hex(6)
        body = {
            "address": f"{chosen_local}@{chosen_domain}",
            "password": password or secrets.token_urlsafe(18),
        }
        response = await self._request("POST", self._url("/accounts"), json_body=body)
        payload = response.json()
        account = payload.get("account") or {}
        return Account(
            address=str(account.get("address") or body["address"]),
            token=str(payload.get("token") or ""),
            provider=self.id,
            expires_at=payload.get("expires_at") or account.get("expires_at"),
            requested_address=address,
            detail={"accountId": account.get("id")},
        )

    async def inbox(self, secret, token) -> list[Message]:
        payload = (
            await self._request(
                "GET", self._url("/messages"), params={"limit": 100}, headers={"Authorization": f"Bearer {token}"}
            )
        ).json()
        result = []
        for item in payload.get("items", []):
            if not isinstance(item, dict):
                continue
            text = str(item.get("preview") or item.get("text_body") or "")
            result.append(
                Message(
                    id=str(item.get("id")),
                    provider=self.id,
                    sender_name=str(item.get("sender_name") or ""),
                    sender_address=str(item.get("sender_email") or ""),
                    recipient=str(item.get("recipient") or ""),
                    subject=str(item.get("subject") or "(no subject)"),
                    intro=text,
                    text=text,
                    html="",
                    created_at=_iso(item.get("received_at")),
                    seen=bool(item.get("read")),
                )
            )
        return result

    async def message(self, secret, token, message_id) -> Message:
        item = (
            await self._request(
                "GET",
                self._url(f"/messages/{urllib.parse.quote(message_id, safe='')}"),
                headers={"Authorization": f"Bearer {token}"},
            )
        ).json()
        text = str(item.get("text_body") or "")
        html = str(item.get("sanitized_html_body") or "")
        return Message(
            id=str(item.get("id") or message_id),
            provider=self.id,
            sender_name=str(item.get("sender_name") or ""),
            sender_address=str(item.get("sender_email") or ""),
            recipient=str(item.get("recipient") or ""),
            subject=str(item.get("subject") or "(no subject)"),
            intro=text,
            text=text or _html_text(html),
            html=html,
            created_at=_iso(item.get("received_at")),
            seen=bool(item.get("read")),
        )

    async def mark_seen(self, secret, token, message_id) -> None:
        await self._request(
            "PATCH",
            self._url(f"/messages/{urllib.parse.quote(message_id, safe='')}"),
            headers={"Authorization": f"Bearer {token}"},
            json_body={"read": True},
        )

    async def delete_account(self, secret, token) -> None:
        await self._request("DELETE", self._url("/accounts/me"), headers={"Authorization": f"Bearer {token}"})
