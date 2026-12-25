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


class LinshiAdapter(HttpAdapter):
    id = "linshi"
    name = "Linshi"
    docs = "https://linshi.xyz/"
    base = "https://linshi.xyz"
    priority = 30
    capabilities = frozenset({"domains", "create", "token", "inbox", "message", "delete-message"})
    known_domains = ("linshi.xyz",)

    async def health(self, secret: str | None) -> dict[str, Any]:
        await self._request("GET", self._url("/api/mails/probe"))
        return {"status": "healthy"}

    async def domains(self, secret: str | None) -> list[Domain]:
        return [Domain("linshi.xyz", self.id)]

    async def create(self, secret, *, address=None, domain=None, local=None, password=None) -> Account:
        chosen_local = (local or (address.split("@")[0] if address and "@" in address else None) or secrets.token_hex(6)).lower()
        chosen_local = re.sub(r"[^a-z0-9._+-]", "", chosen_local)[:64] or secrets.token_hex(6)
        chosen_address = f"{chosen_local}@linshi.xyz"
        return Account(
            address=chosen_address,
            token=chosen_address,
            provider=self.id,
            requested_address=address,
            fallback=bool(address and address.lower() != chosen_address),
        )

    async def _fetch(self, token: str) -> list[dict[str, Any]]:
        local = token.split("@", 1)[0]
        payload = (
            await self._request("GET", self._url(f"/api/mails/{urllib.parse.quote(local, safe='')}"))
        ).json()
        if not isinstance(payload, list):
            raise ProviderError("Linshi returned an unexpected inbox payload", provider=self.id, retryable=True)
        return [entry for entry in payload if isinstance(entry, dict)]

    @staticmethod
    def _raw_id(raw: dict[str, Any]) -> str:
        connection = raw.get("connection")
        if isinstance(connection, dict) and connection.get("id"):
            return str(connection["id"])
        for key in ("id", "messageId", "message_id"):
            if raw.get(key):
                return str(raw[key])
        return _message_id(raw.get("subject"), raw.get("text"), raw.get("html"))

    @staticmethod
    def _raw_sender(raw: dict[str, Any]) -> tuple[str, str]:
        items = raw.get("from")
        if isinstance(items, list):
            for item in items:
                if isinstance(item, dict) and item.get("address"):
                    return str(item.get("name") or ""), str(item["address"])
        headers = raw.get("headers")
        return _sender(headers.get("from") if isinstance(headers, dict) else "")

    async def inbox(self, secret, token) -> list[Message]:
        result = []
        for raw in await self._fetch(token):
            name, address = self._raw_sender(raw)
            text = str(raw.get("text") or _html_text(str(raw.get("html") or "")))
            result.append(
                Message(
                    id=self._raw_id(raw),
                    provider=self.id,
                    sender_name=name,
                    sender_address=address,
                    recipient=token,
                    subject=str(raw.get("subject") or "(no subject)"),
                    intro=text,
                    text=text,
                    html=str(raw.get("html") or ""),
                    created_at=_iso((raw.get("headers") or {}).get("date") if isinstance(raw.get("headers"), dict) else None),
                )
            )
        return result

    async def message(self, secret, token, message_id) -> Message:
        for raw in await self._fetch(token):
            if self._raw_id(raw) != message_id:
                continue
            name, address = self._raw_sender(raw)
            text = str(raw.get("text") or _html_text(str(raw.get("html") or "")))
            return Message(
                id=message_id,
                provider=self.id,
                sender_name=name,
                sender_address=address,
                recipient=token,
                subject=str(raw.get("subject") or "(no subject)"),
                intro=text,
                text=text,
                html=str(raw.get("html") or ""),
                created_at=_iso((raw.get("headers") or {}).get("date") if isinstance(raw.get("headers"), dict) else None),
            )
        raise ProviderError("message not found", provider=self.id, status=404, permanent=True)

    async def delete_message(self, secret, token, message_id) -> None:
        db.hide_message(token, message_id)
