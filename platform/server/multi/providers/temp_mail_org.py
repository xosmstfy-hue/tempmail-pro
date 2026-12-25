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


class TempMailOrgAdapter(HttpAdapter):
    id = "temp-mail.org"
    name = "Temp-Mail.org"
    docs = "https://temp-mail.org/en/api"
    base = "https://temp-mail44.p.rapidapi.com/api/v3"
    priority = 90
    requires_key = True
    key_label = "RapidAPI key"
    capabilities = frozenset({"domains", "create", "inbox", "message", "delete-account"})

    def _headers(self, secret: str | None) -> dict[str, str]:
        if not secret:
            raise ProviderError("Temp-Mail.org RapidAPI key is not configured", provider=self.id, permanent=True)
        return {"X-RapidAPI-Key": secret, "X-RapidAPI-Host": "temp-mail44.p.rapidapi.com"}

    async def health(self, secret: str | None) -> dict[str, Any]:
        await self._request("GET", self._url("/domains"), headers=self._headers(secret))
        return {"status": "healthy"}

    async def domains(self, secret: str | None) -> list[Domain]:
        payload = (await self._request("GET", self._url("/domains"), headers=self._headers(secret))).json()
        items = payload.get("domains") if isinstance(payload, dict) else payload
        return [
            Domain(str(item["domain"] if isinstance(item, dict) else item).lower(), self.id)
            for item in items or []
            if (item.get("domain") if isinstance(item, dict) else item)
        ]

    async def create(self, secret, *, address=None, domain=None, local=None, password=None) -> Account:
        payload = (await self._request("POST", self._url("/email/new"), headers=self._headers(secret), json_body={})).json()
        data = payload.get("email") or payload
        return Account(
            address=str(data.get("address") or data.get("email") or ""),
            token=str(data.get("token") or data.get("id") or ""),
            provider=self.id,
            requested_address=address,
            fallback=bool(address and str(data.get("address") or data.get("email") or "").lower() != address.lower()),
        )

    async def inbox(self, secret, token) -> list[Message]:
        payload = (
            await self._request(
                "GET", self._url(f"/email/{urllib.parse.quote(token, safe='')}/messages"), headers=self._headers(secret)
            )
        ).json()
        items = payload.get("messages") if isinstance(payload, dict) else payload
        result = []
        for item in items or []:
            if not isinstance(item, dict):
                continue
            name, address = _sender(item.get("from"))
            result.append(
                Message(
                    id=str(item.get("id") or item.get("_id")),
                    provider=self.id,
                    sender_name=name,
                    sender_address=address,
                    recipient=str(item.get("to") or ""),
                    subject=str(item.get("subject") or "(no subject)"),
                    intro=str(item.get("intro") or item.get("preview") or ""),
                    text="",
                    html="",
                    created_at=_iso(item.get("createdAt") or item.get("date")),
                )
            )
        return result

    async def message(self, secret, token, message_id) -> Message:
        payload = (
            await self._request(
                "GET",
                self._url(f"/email/{urllib.parse.quote(token, safe='')}/messages/{urllib.parse.quote(message_id, safe='')}"),
                headers=self._headers(secret),
            )
        ).json()
        data = payload.get("message") or payload
        html = str(data.get("body") or data.get("html") or "")
        name, address = _sender(data.get("from"))
        return Message(
            id=str(data.get("id") or message_id),
            provider=self.id,
            sender_name=name,
            sender_address=address,
            recipient=str(data.get("to") or ""),
            subject=str(data.get("subject") or "(no subject)"),
            intro="",
            text=str(data.get("text") or _html_text(html)),
            html=html,
            created_at=_iso(data.get("createdAt") or data.get("date")),
        )

    async def delete_account(self, secret, token) -> None:
        await self._request("DELETE", self._url(f"/email/{urllib.parse.quote(token, safe='')}"), headers=self._headers(secret))
