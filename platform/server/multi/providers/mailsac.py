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


class MailsacAdapter(HttpAdapter):
    id = "mailsac"
    name = "Mailsac"
    docs = "https://mailsac.com/pages/email-testing-api/"
    base = "https://mailsac.com/api"
    priority = 75
    requires_key = True
    capabilities = frozenset({"domains", "create", "inbox", "message", "delete-message", "delete-account"})

    def _headers(self, secret: str | None) -> dict[str, str]:
        if not secret:
            raise ProviderError("Mailsac API key is not configured", provider=self.id, permanent=True)
        return {"Mailsac-Key": secret}

    async def health(self, secret: str | None) -> dict[str, Any]:
        await self._request("GET", self._url("/domains"), headers=self._headers(secret))
        return {"status": "healthy"}

    async def domains(self, secret: str | None) -> list[Domain]:
        payload = (await self._request("GET", self._url("/domains"), headers=self._headers(secret))).json()
        items = payload if isinstance(payload, list) else payload.get("domains", [])
        return [
            Domain(str(item["domain"] if isinstance(item, dict) else item).lower(), self.id)
            for item in items or []
            if (item.get("domain") if isinstance(item, dict) else item)
        ]

    async def create(self, secret, *, address=None, domain=None, local=None, password=None) -> Account:
        if not address:
            domains = await self.domains(secret)
            if not domains:
                raise ProviderError("Mailsac has no available domain", provider=self.id, retryable=True)
            address = f"{secrets.token_hex(6)}@{domains[0].domain}"
        await self._request("POST", self._url(f"/addresses/{urllib.parse.quote(address, safe='')}"), headers=self._headers(secret), json_body={})
        return Account(address=address, token=address, provider=self.id, requested_address=address)

    async def inbox(self, secret, token) -> list[Message]:
        payload = (
            await self._request(
                "GET",
                self._url(f"/addresses/{urllib.parse.quote(token, safe='')}/messages"),
                params={"limit": 50},
                headers=self._headers(secret),
            )
        ).json()
        result = []
        for item in payload if isinstance(payload, list) else []:
            if not isinstance(item, dict):
                continue
            name, address = _sender(item.get("from"))
            result.append(
                Message(
                    id=str(item.get("_id")),
                    provider=self.id,
                    sender_name=name,
                    sender_address=address,
                    recipient=token,
                    subject=str(item.get("subject") or "(no subject)"),
                    intro=str(item.get("preview") or ""),
                    text="",
                    html="",
                    created_at=_iso(item.get("received")),
                    seen=bool(item.get("read")),
                )
            )
        return result

    async def message(self, secret, token, message_id) -> Message:
        payload = (
            await self._request(
                "GET",
                self._url(f"/addresses/{urllib.parse.quote(token, safe='')}/messages/{urllib.parse.quote(message_id, safe='')}"),
                headers=self._headers(secret),
            )
        ).json()
        html = str(payload.get("html") or "")
        name, address = _sender(payload.get("from"))
        return Message(
            id=str(payload.get("_id") or message_id),
            provider=self.id,
            sender_name=name,
            sender_address=address,
            recipient=token,
            subject=str(payload.get("subject") or "(no subject)"),
            intro="",
            text=str(payload.get("text") or _html_text(html)),
            html=html,
            created_at=_iso(payload.get("received")),
        )

    async def delete_message(self, secret, token, message_id) -> None:
        await self._request(
            "DELETE",
            self._url(f"/addresses/{urllib.parse.quote(token, safe='')}/messages/{urllib.parse.quote(message_id, safe='')}"),
            headers=self._headers(secret),
        )

    async def delete_account(self, secret, token) -> None:
        await self._request("DELETE", self._url(f"/addresses/{urllib.parse.quote(token, safe='')}"), headers=self._headers(secret))
