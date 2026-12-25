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


class MailSlurpAdapter(HttpAdapter):
    id = "mailslurp"
    name = "MailSlurp"
    docs = "https://www.mailslurp.com/"
    base = "https://api.mailslurp.com"
    priority = 85
    requires_key = True
    capabilities = frozenset({"create", "inbox", "message", "delete-message", "delete-account"})

    def _headers(self, secret: str | None) -> dict[str, str]:
        if not secret:
            raise ProviderError("MailSlurp API key is not configured", provider=self.id, permanent=True)
        return {"x-api-key": secret}

    async def health(self, secret: str | None) -> dict[str, Any]:
        await self._request("GET", self._url("/inboxes"), params={"size": 1}, headers=self._headers(secret))
        return {"status": "healthy"}

    async def create(self, secret, *, address=None, domain=None, local=None, password=None) -> Account:
        body: dict[str, Any] = {"expiresIn": 3_600_000}
        if address:
            body["emailAddress"] = address
        payload = (
            await self._request("POST", self._url("/inboxes"), headers=self._headers(secret), json_body=body)
        ).json()
        return Account(
            address=str(payload.get("emailAddress") or ""),
            token=str(payload.get("id") or ""),
            provider=self.id,
            requested_address=address,
            fallback=bool(address and str(payload.get("emailAddress") or "").lower() != address.lower()),
        )

    async def inbox(self, secret, token) -> list[Message]:
        payload = (
            await self._request(
                "GET", self._url(f"/inboxes/{urllib.parse.quote(token, safe='')}/emails"), headers=self._headers(secret)
            )
        ).json()
        items = payload.get("content") if isinstance(payload, dict) else payload
        result = []
        for item in items or []:
            if not isinstance(item, dict):
                continue
            name, address = _sender(item.get("from"))
            result.append(
                Message(
                    id=str(item.get("id")),
                    provider=self.id,
                    sender_name=name,
                    sender_address=address,
                    recipient=str(item.get("to") or ""),
                    subject=str(item.get("subject") or "(no subject)"),
                    intro=str(item.get("body") or "")[:180],
                    text="",
                    html="",
                    created_at=_iso(item.get("createdAt")),
                    seen=bool(item.get("read")),
                )
            )
        return result

    async def message(self, secret, token, message_id) -> Message:
        payload = (
            await self._request("GET", self._url(f"/emails/{urllib.parse.quote(message_id, safe='')}"), headers=self._headers(secret))
        ).json()
        html = str(payload.get("body") or "")
        name, address = _sender(payload.get("from"))
        return Message(
            id=str(payload.get("id") or message_id),
            provider=self.id,
            sender_name=name,
            sender_address=address,
            recipient=str(payload.get("to") or ""),
            subject=str(payload.get("subject") or "(no subject)"),
            intro="",
            text=_html_text(html),
            html=html,
            created_at=_iso(payload.get("createdAt")),
        )

    async def delete_message(self, secret, token, message_id) -> None:
        await self._request("DELETE", self._url(f"/emails/{urllib.parse.quote(message_id, safe='')}"), headers=self._headers(secret))

    async def delete_account(self, secret, token) -> None:
        await self._request("DELETE", self._url(f"/inboxes/{urllib.parse.quote(token, safe='')}"), headers=self._headers(secret))
