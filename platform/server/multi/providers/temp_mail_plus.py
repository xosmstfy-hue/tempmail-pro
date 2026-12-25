"""Temp-Mail.plus.

The former adapter pointed at ``temp-mail.plus`` (with a hyphen), a host that
does not resolve, and used invented ``/api/v1`` paths. The real service lives at
``tempmail.plus`` and its public API is unauthenticated:

* ``GET  /api/mails?email=<address>&limit=<n>``  -> ``mail_list``
* ``GET  /api/mails/<mail_id>?email=<address>``  -> one message
* ``DELETE /api/mails/<mail_id>?email=<address>`` -> ``{"result": true}``

Every endpoint below was exercised against the live service before it was
committed.
"""
from __future__ import annotations

import secrets
import urllib.parse
from typing import Any

from ... import config
from .base import Account, Domain, Message, ProviderError
from .common import _html_text, _iso, _sender
from .http import HttpMailProvider


class TempMailPlusAdapter(HttpMailProvider):
    id = "temp-mail.plus"
    name = "Temp-Mail.plus"
    docs = "https://tempmail.plus/en/api"
    base = "https://tempmail.plus"
    priority = 55
    requires_key = False
    capabilities = frozenset({"domains", "create", "inbox", "message", "delete-message"})
    known_domains = (
        "tempmail.plus",
        "rover.info",
        "fexpost.com",
        "fexbox.org",
        "fexbox.ru",
        "chitthi.in",
        "any.pink",
        "mere.post",
        "mefor.ru",
        "spicysoda.com",
        "tinkmail.com",
    )

    def _headers(self) -> dict[str, str]:
        # The public API rejects requests without a same-origin referer.
        return {"Origin": self.base, "Referer": f"{self.base}/"}

    async def health(self, secret: str | None) -> dict[str, Any]:
        await self._mailbox("probe@tempmail.plus", limit=1)
        return {"status": "healthy", "domains": len(self.known_domains)}

    async def domains(self, secret: str | None) -> list[Domain]:
        return [Domain(domain, self.id) for domain in self.known_domains]

    def _normalise(self, address: str | None, domain: str | None, local: str | None) -> str:
        chosen_domain = (domain or (address.split("@")[-1] if address and "@" in address else None) or "").lower()
        if chosen_domain not in self.known_domains:
            chosen_domain = self.known_domains[0]
        chosen_local = (
            local or (address.split("@")[0] if address and "@" in address else None) or secrets.token_hex(5)
        ).lower()
        chosen_local = "".join(ch for ch in chosen_local if ch.isalnum() or ch in "._-")[:64] or secrets.token_hex(5)
        return f"{chosen_local}@{chosen_domain}"

    async def create(self, secret, *, address=None, domain=None, local=None, password=None) -> Account:
        chosen = self._normalise(address, domain, local)
        # Confirm the mailbox is reachable before handing it to the caller.
        await self._mailbox(chosen, limit=1)
        return Account(
            address=chosen,
            token=chosen,
            provider=self.id,
            requested_address=address,
            fallback=bool(address and address.lower() != chosen),
        )

    async def _mailbox(self, address: str, *, limit: int) -> dict[str, Any]:
        payload = (
            await self._request(
                "GET",
                self._url("/api/mails"),
                params={"email": address, "limit": limit},
                headers=self._headers(),
            )
        ).json()
        if isinstance(payload, dict) and payload.get("result") is False:
            err = payload.get("err") or {}
            raise ProviderError(
                f"Temp-Mail.plus: {err.get('msg') or 'request rejected'}",
                provider=self.id,
                status=429 if err.get("code") == 1022 else None,
                permanent=err.get("code") == 1022,
            )
        return payload if isinstance(payload, dict) else {}

    async def inbox(self, secret, token) -> list[Message]:
        payload = await self._mailbox(token, limit=50)
        result = []
        for item in payload.get("mail_list") or []:
            if not isinstance(item, dict):
                continue
            sender = str(item.get("from_mail") or "")
            result.append(
                Message(
                    id=str(item.get("mail_id") or ""),
                    provider=self.id,
                    sender_name=str(item.get("from_name") or ""),
                    sender_address=sender,
                    recipient=token,
                    subject=str(item.get("subject") or "(no subject)"),
                    intro="",
                    text="",
                    html="",
                    created_at=_iso(item.get("timestamp")),
                    seen=not bool(item.get("is_new")),
                    attachments=[{}] * int(item.get("attachment_count") or 0),
                )
            )
        return result

    async def message(self, secret, token, message_id) -> Message:
        payload = (
            await self._request(
                "GET",
                self._url(f"/api/mails/{urllib.parse.quote(str(message_id), safe='')}"),
                params={"email": token},
                headers=self._headers(),
            )
        ).json()
        if not isinstance(payload, dict) or payload.get("result") is False:
            raise ProviderError("message not found", provider=self.id, status=404, permanent=True)
        html = str(payload.get("html") or "")
        name, address = _sender(payload.get("from"))
        attachments = payload.get("attachments")
        return Message(
            id=str(message_id),
            provider=self.id,
            sender_name=str(payload.get("from_name") or name),
            sender_address=str(payload.get("from_mail") or address),
            recipient=token,
            subject=str(payload.get("subject") or "(no subject)"),
            intro="",
            text=str(payload.get("text") or _html_text(html)),
            html=html,
            created_at=_iso(payload.get("timestamp") or payload.get("date")),
            attachments=[item for item in attachments or [] if isinstance(item, dict)],
        )

    async def delete_message(self, secret, token, message_id) -> None:
        payload = (
            await self._request(
                "DELETE",
                self._url(f"/api/mails/{urllib.parse.quote(str(message_id), safe='')}"),
                params={"email": token},
                headers=self._headers(),
            )
        ).json()
        if isinstance(payload, dict) and payload.get("result") is False:
            raise ProviderError("message could not be deleted", provider=self.id, status=404, permanent=True)
