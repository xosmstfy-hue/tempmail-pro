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


class MailTmAdapter(HttpAdapter):
    id = "mail.tm"
    name = "Mail.tm"
    docs = "https://docs.mail.tm/"
    base = "https://api.mail.tm"
    priority = 40
    capabilities = frozenset(
        {"domains", "create", "token", "inbox", "message", "mark-seen", "delete-message", "delete-account"}
    )

    async def health(self, secret: str | None) -> dict[str, Any]:
        payload = (await self._request("GET", self._url("/domains"), params={"page": 1})).json()
        entries = payload if isinstance(payload, list) else payload.get("hydra:member", [])
        active = [item for item in entries if isinstance(item, dict) and item.get("isActive", True)]
        # Reachable but with zero domains means it cannot hand out an address;
        # the app shows that as "slow" rather than "working".
        return {"status": "healthy" if active else "degraded", "domains": len(active)}

    async def domains(self, secret: str | None) -> list[Domain]:
        payload = (await self._request("GET", self._url("/domains"), params={"page": 1})).json()
        entries = payload if isinstance(payload, list) else payload.get("hydra:member", [])
        return [
            Domain(str(item["domain"]).lower(), self.id, bool(item.get("isActive", True)))
            for item in entries
            if isinstance(item, dict) and item.get("domain") and item.get("isActive", True)
        ]

    async def create(self, secret, *, address=None, domain=None, local=None, password=None) -> Account:
        available = [item.domain for item in await self.domains(secret) if item.active]
        if not available:
            raise ProviderError("Mail.tm has no active domain", provider=self.id, retryable=True)
        chosen_domain = (domain or (address.split("@")[-1] if address and "@" in address else None) or available[0]).lower()
        if chosen_domain not in available:
            chosen_domain = available[0]
        chosen_local = (local or (address.split("@")[0] if address and "@" in address else None) or secrets.token_hex(6)).lower()
        chosen_local = re.sub(r"[^a-z0-9._-]", "", chosen_local)[:64] or secrets.token_hex(6)
        chosen_address = f"{chosen_local}@{chosen_domain}"
        chosen_password = password or secrets.token_urlsafe(18)
        account = (
            await self._request(
                "POST", self._url("/accounts"), json_body={"address": chosen_address, "password": chosen_password}
            )
        ).json()
        token_payload = (
            await self._request(
                "POST", self._url("/token"), json_body={"address": chosen_address, "password": chosen_password}
            )
        ).json()
        return Account(
            address=str(account.get("address") or chosen_address),
            token=str(token_payload.get("token") or ""),
            provider=self.id,
            requested_address=address,
            detail={"accountId": account.get("id")},
        )

    async def inbox(self, secret, token) -> list[Message]:
        payload = (
            await self._request(
                "GET", self._url("/messages"), params={"page": 1}, headers={"Authorization": f"Bearer {token}"}
            )
        ).json()
        entries = payload if isinstance(payload, list) else payload.get("hydra:member", [])
        result = []
        for item in entries:
            if not isinstance(item, dict):
                continue
            name, address = _sender(item.get("from"))
            result.append(
                Message(
                    id=str(item.get("id")),
                    provider=self.id,
                    sender_name=name,
                    sender_address=address,
                    recipient=str((item.get("to") or [{}])[0].get("address") or ""),
                    subject=str(item.get("subject") or "(no subject)"),
                    intro=str(item.get("intro") or ""),
                    text="",
                    html="",
                    created_at=_iso(item.get("createdAt")),
                    seen=bool(item.get("seen")),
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
        name, address = _sender(item.get("from"))
        html = "\n".join(str(part) for part in item.get("html") or [] if part)
        return Message(
            id=str(item.get("id") or message_id),
            provider=self.id,
            sender_name=name,
            sender_address=address,
            recipient=str((item.get("to") or [{}])[0].get("address") or ""),
            subject=str(item.get("subject") or "(no subject)"),
            intro=str(item.get("intro") or ""),
            text=str(item.get("text") or _html_text(html)),
            html=html,
            created_at=_iso(item.get("createdAt")),
            seen=bool(item.get("seen")),
        )

    async def mark_seen(self, secret, token, message_id) -> None:
        await self._request(
            "PATCH",
            self._url(f"/messages/{urllib.parse.quote(message_id, safe='')}"),
            headers={"Authorization": f"Bearer {token}"},
            json_body={"seen": True},
        )

    async def delete_message(self, secret, token, message_id) -> None:
        await self._request(
            "DELETE",
            self._url(f"/messages/{urllib.parse.quote(message_id, safe='')}"),
            headers={"Authorization": f"Bearer {token}"},
        )

    async def delete_account(self, secret, token) -> None:
        me = (await self._request("GET", self._url("/me"), headers={"Authorization": f"Bearer {token}"})).json()
        account_id = str(me.get("id") or me.get("address") or "")
        if account_id:
            await self._request(
                "DELETE", self._url(f"/accounts/{urllib.parse.quote(account_id, safe='')}"),
                headers={"Authorization": f"Bearer {token}"},
            )
