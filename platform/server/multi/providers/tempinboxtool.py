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


class TempInboxToolAdapter(HttpAdapter):
    id = "tempinboxtool"
    name = "TempInboxTool"
    docs = "https://tempinboxtool.com/en/temp-mail-api/"
    base = "https://tempinboxtool.com/api/v1"
    priority = 60
    requires_key = True
    capabilities = frozenset({"domains", "create", "inbox", "message", "delete-message", "delete-account"})

    def _headers(self, secret: str | None) -> dict[str, str]:
        if not secret:
            raise ProviderError("TempInboxTool API key is not configured", provider=self.id, permanent=True)
        return {"Authorization": f"Bearer {secret}"}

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
        body: dict[str, Any] = {"ttl": 3600}
        if domain:
            body["domain"] = domain
        payload = (
            await self._request("POST", self._url("/mailboxes"), headers=self._headers(secret), json_body=body)
        ).json()
        return Account(
            address=str(payload.get("address") or ""),
            token=str(payload.get("id") or ""),
            provider=self.id,
            requested_address=address,
            fallback=bool(address and str(payload.get("address") or "").lower() != address.lower()),
        )

    async def inbox(self, secret, token) -> list[Message]:
        payload = (
            await self._request(
                "GET",
                self._url(f"/mailboxes/{urllib.parse.quote(token, safe='')}/messages"),
                headers=self._headers(secret),
            )
        ).json()
        items = payload.get("messages") if isinstance(payload, dict) else payload
        result = []
        for item in items or []:
            if not isinstance(item, dict):
                continue
            name, address = _sender(item.get("from") or item.get("sender"))
            result.append(
                Message(
                    id=str(item.get("id")),
                    provider=self.id,
                    sender_name=str(item.get("sender_name") or name),
                    sender_address=address,
                    recipient=str(item.get("to") or ""),
                    subject=str(item.get("subject") or "(no subject)"),
                    intro=str(item.get("preview") or item.get("intro") or ""),
                    text="",
                    html="",
                    created_at=_iso(item.get("received_at") or item.get("created_at")),
                    seen=bool(item.get("seen")),
                )
            )
        return result

    async def message(self, secret, token, message_id) -> Message:
        payload = (
            await self._request(
                "GET",
                self._url(f"/mailboxes/{urllib.parse.quote(token, safe='')}/messages/{urllib.parse.quote(message_id, safe='')}"),
                headers=self._headers(secret),
            )
        ).json()
        html = str(payload.get("html") or "")
        name, address = _sender(payload.get("from") or payload.get("sender"))
        return Message(
            id=str(payload.get("id") or message_id),
            provider=self.id,
            sender_name=str(payload.get("sender_name") or name),
            sender_address=address,
            recipient=str(payload.get("to") or ""),
            subject=str(payload.get("subject") or "(no subject)"),
            intro="",
            text=str(payload.get("text") or _html_text(html)),
            html=html,
            created_at=_iso(payload.get("received_at") or payload.get("created_at")),
        )

    async def delete_message(self, secret, token, message_id) -> None:
        await self._request(
            "DELETE",
            self._url(f"/mailboxes/{urllib.parse.quote(token, safe='')}/messages/{urllib.parse.quote(message_id, safe='')}"),
            headers=self._headers(secret),
        )

    async def delete_account(self, secret, token) -> None:
        await self._request(
            "DELETE", self._url(f"/mailboxes/{urllib.parse.quote(token, safe='')}"), headers=self._headers(secret)
        )
