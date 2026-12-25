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


class TempMailFishAdapter(HttpAdapter):
    id = "tempmail.fish"
    name = "TempMail.fish"
    docs = "https://tempmail.fish/api"
    base = "https://api.tempmail.fish/v1"
    priority = 70
    requires_key = True
    capabilities = frozenset({"domains", "create", "inbox", "message", "delete-account"})

    def _headers(self, secret: str | None) -> dict[str, str]:
        if not secret:
            raise ProviderError("TempMail.fish API key is not configured", provider=self.id, permanent=True)
        return {"X-API-Key": secret}

    async def health(self, secret: str | None) -> dict[str, Any]:
        await self._request("GET", self._url("/emails/domains"), headers=self._headers(secret))
        return {"status": "healthy"}

    async def domains(self, secret: str | None) -> list[Domain]:
        payload = (await self._request("GET", self._url("/emails/domains"), headers=self._headers(secret))).json()
        items = payload if isinstance(payload, list) else payload.get("domains", [])
        return [
            Domain(str(item["domain"] if isinstance(item, dict) else item).lower(), self.id)
            for item in items or []
            if (item.get("domain") if isinstance(item, dict) else item)
        ]

    async def create(self, secret, *, address=None, domain=None, local=None, password=None) -> Account:
        if address and "@" in address and (domain or address.split("@")[-1]):
            body = {"alias": address.split("@")[0], "domain": address.split("@")[-1]}
            payload = (
                await self._request("POST", self._url("/emails/custom"), headers=self._headers(secret), json_body=body)
            ).json()
        else:
            payload = (await self._request("POST", self._url("/emails"), headers=self._headers(secret))).json()
        return Account(
            address=str(payload.get("email") or ""),
            token=str(payload.get("email") or ""),
            provider=self.id,
            requested_address=address,
            fallback=bool(address and str(payload.get("email") or "").lower() != address.lower()),
        )

    async def inbox(self, secret, token) -> list[Message]:
        payload = (
            await self._request("GET", self._url(f"/emails/{urllib.parse.quote(token, safe='')}"), headers=self._headers(secret))
        ).json()
        items = payload if isinstance(payload, list) else payload.get("emails", [])
        result = []
        for item in items or []:
            if not isinstance(item, dict):
                continue
            name, address = _sender(item.get("from"))
            text = str(item.get("textBody") or "")
            result.append(
                Message(
                    id=str(item.get("id") or _message_id(item.get("from"), item.get("subject"), item.get("timestamp"))),
                    provider=self.id,
                    sender_name=name,
                    sender_address=address,
                    recipient=str(item.get("to") or ""),
                    subject=str(item.get("subject") or "(no subject)"),
                    intro=text,
                    text=text,
                    html=str(item.get("htmlBody") or ""),
                    created_at=_iso(item.get("timestamp")),
                )
            )
        return result

    async def message(self, secret, token, message_id) -> Message:
        for item in await self.inbox(secret, token):
            if item.id == message_id:
                return item
        raise ProviderError("message not found", provider=self.id, status=404, permanent=True)

    async def delete_account(self, secret, token) -> None:
        await self._request("DELETE", self._url(f"/emails/{urllib.parse.quote(token, safe='')}"), headers=self._headers(secret))
