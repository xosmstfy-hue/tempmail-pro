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


class TempFastMailAdapter(HttpAdapter):
    id = "tempfastmail"
    name = "Temp Fast Mail"
    docs = "https://tempfastmail.com/api-documentation"
    base = "https://tempfastmail.com"
    priority = 15
    capabilities = frozenset({"create", "inbox", "message"})

    async def health(self, secret: str | None) -> dict[str, Any]:
        await self._request("GET", self._url("/"))
        return {"status": "healthy"}

    async def create(self, secret, *, address=None, domain=None, local=None, password=None) -> Account:
        payload = (await self._request("POST", self._url("/api/email-box"))).json()
        return Account(
            address=str(payload["email"]),
            token=str(payload["uuid"]),
            provider=self.id,
            requested_address=address,
            fallback=bool(address and str(payload["email"]).lower() != address.lower()),
            detail={"expiresInHours": 48},
        )

    async def inbox(self, secret, token) -> list[Message]:
        payload = (await self._request("GET", self._url(f"/api/email-box/{urllib.parse.quote(token, safe='')}/emails"))).json()
        result = []
        for item in payload if isinstance(payload, list) else []:
            if not isinstance(item, dict):
                continue
            sender_name, sender_address = _sender(item.get("from_name") or item.get("from"))
            result.append(
                Message(
                    id=str(item.get("uuid")),
                    provider=self.id,
                    sender_name=sender_name,
                    sender_address=str(item.get("from") or sender_address),
                    recipient=str(item.get("real_to") or ""),
                    subject=str(item.get("subject") or "(no subject)"),
                    intro="",
                    text="",
                    html="",
                    created_at=_iso(item.get("received_at")),
                )
            )
        return result

    async def message(self, secret, token, message_id) -> Message:
        item = (
            await self._request(
                "GET",
                self._url(
                    f"/api/email-box/{urllib.parse.quote(token, safe='')}/email/{urllib.parse.quote(message_id, safe='')}"
                ),
            )
        ).json()
        html = str(item.get("html") or "")
        sender_name, sender_address = _sender(item.get("from_name") or item.get("from"))
        return Message(
            id=str(item.get("uuid") or message_id),
            provider=self.id,
            sender_name=sender_name,
            sender_address=str(item.get("from") or sender_address),
            recipient=str(item.get("real_to") or ""),
            subject=str(item.get("subject") or "(no subject)"),
            intro="",
            text=_html_text(html),
            html=html,
            created_at=_iso(item.get("received_at")),
        )
