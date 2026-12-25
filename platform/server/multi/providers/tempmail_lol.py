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


class TempMailLolAdapter(HttpAdapter):
    id = "tempmail.lol"
    name = "TempMail.lol"
    docs = "https://tempmail.lol/api"
    base = "https://api.tempmail.lol/v2"
    priority = 50
    requires_key = True
    capabilities = frozenset({"create", "inbox", "message"})

    def _headers(self, secret: str | None) -> dict[str, str]:
        return {"Authorization": f"Bearer {secret}"} if secret else {}

    async def health(self, secret: str | None) -> dict[str, Any]:
        if not secret:
            raise ProviderError("TempMail.lol API key is not configured", provider=self.id, permanent=True)
        await self._request("GET", self._url("/inbox"), params={"token": "probe"}, headers=self._headers(secret))
        return {"status": "healthy"}

    async def create(self, secret, *, address=None, domain=None, local=None, password=None) -> Account:
        body = {"domain": domain, "prefix": local or (address.split("@")[0] if address and "@" in address else None)}
        payload = (
            await self._request("POST", self._url("/inbox/create"), headers=self._headers(secret), json_body=body)
        ).json()
        return Account(
            address=str(payload["address"]),
            token=str(payload["token"]),
            provider=self.id,
            requested_address=address,
            fallback=bool(address and str(payload["address"]).lower() != address.lower()),
        )

    async def _emails(self, token: str) -> list[dict[str, Any]]:
        payload = (await self._request("GET", self._url("/inbox"), params={"token": token})).json()
        if payload.get("expired"):
            raise ProviderError("TempMail.lol inbox expired", provider=self.id, status=410, permanent=True)
        return [item for item in payload.get("emails") or [] if isinstance(item, dict)]

    async def inbox(self, secret, token) -> list[Message]:
        result = []
        for item in await self._emails(token):
            name, address = _sender(item.get("from"))
            body = str(item.get("body") or "")
            html = str(item.get("html") or "")
            result.append(
                Message(
                    id=str(item.get("id") or _message_id(item.get("from"), item.get("subject"), item.get("date"))),
                    provider=self.id,
                    sender_name=name,
                    sender_address=address,
                    recipient=str(item.get("to") or ""),
                    subject=str(item.get("subject") or "(no subject)"),
                    intro=body,
                    text=body or _html_text(html),
                    html=html,
                    created_at=_iso(item.get("date")),
                )
            )
        return result

    async def message(self, secret, token, message_id) -> Message:
        for item in await self.inbox(secret, token):
            if item.id == message_id:
                return item
        raise ProviderError("message not found", provider=self.id, status=404, permanent=True)
