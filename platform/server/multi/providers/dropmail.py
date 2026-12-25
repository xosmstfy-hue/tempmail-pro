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


class DropMailAdapter(HttpAdapter):
    id = "dropmail"
    name = "DropMail"
    docs = "https://dropmail.me/api"
    base = "https://dropmail.me/api/graphql"
    priority = 20
    requires_key = True
    key_label = "DropMail account token"
    capabilities = frozenset({"domains", "create", "inbox", "message"})

    async def _graphql(self, token: str, query: str, variables: dict[str, Any] | None = None) -> dict[str, Any]:
        response = await self._request(
            "POST",
            f"{self.base}/{urllib.parse.quote(token, safe='')}",
            json_body={"query": query, "variables": variables or {}},
        )
        payload = response.json()
        if payload.get("errors"):
            first = payload["errors"][0]
            code = str((first.get("extensions") or {}).get("code") or "")
            message = str(first.get("message") or "DropMail GraphQL error")
            raise ProviderError(
                f"DropMail: {message}",
                provider=self.id,
                code=code,
                permanent=code in {"authentication_error", "legacy_token_disabled", "invalid_token"},
                retryable=code not in {"authentication_error", "legacy_token_disabled"},
            )
        return payload.get("data") or {}

    async def health(self, secret: str | None) -> dict[str, Any]:
        if not secret:
            raise ProviderError("DropMail account token is not configured", provider=self.id, permanent=True)
        await self._graphql(secret, "query {domains {id, name}}")
        return {"status": "healthy"}

    async def domains(self, secret: str | None) -> list[Domain]:
        if not secret:
            return []
        data = await self._graphql(secret, "query {domains {id, name, expiresAt, availableVia}}")
        return [
            Domain(str(item["name"]).lower(), self.id, True, detail={"id": item.get("id")})
            for item in data.get("domains", [])
            if isinstance(item, dict) and item.get("name")
        ]

    async def create(self, secret, *, address=None, domain=None, local=None, password=None) -> Account:
        if not secret:
            raise ProviderError("DropMail account token is not configured", provider=self.id, permanent=True)
        domain_id = None
        if domain:
            for item in await self.domains(secret):
                if item.domain == domain.lower():
                    domain_id = item.detail.get("id")
                    break
        if domain_id:
            query = (
                "mutation ($input: IntroduceSessionInput) "
                "{introduceSession(input: $input) {id, expiresAt, addresses {address}}}"
            )
            data = await self._graphql(secret, query, {"input": {"withAddress": True, "domainId": domain_id}})
        else:
            data = await self._graphql(
                secret, "mutation {introduceSession {id, expiresAt, addresses {address}}}"
            )
        session = data.get("introduceSession") or {}
        addresses = session.get("addresses") or [{}]
        chosen = str(addresses[0].get("address") or "")
        return Account(
            address=chosen,
            token=str(session.get("id") or ""),
            provider=self.id,
            expires_at=session.get("expiresAt"),
            requested_address=address,
            fallback=bool(address and chosen.lower() != address.lower()),
        )

    async def inbox(self, secret, token) -> list[Message]:
        if not secret:
            raise ProviderError("DropMail account token is not configured", provider=self.id, permanent=True)
        query = (
            "query ($id: ID!) {session(id: $id) {addresses {address} "
            "mails {id, rawSize, fromAddr, toAddr, text, headerSubject, headerFrom, receivedAt, html}}}"
        )
        data = await self._graphql(secret, query, {"id": token})
        session = data.get("session") or {}
        recipient = str(((session.get("addresses") or [{}])[0]).get("address") or "")
        result = []
        for item in session.get("mails", []) or []:
            if not isinstance(item, dict):
                continue
            name, address = _sender(item.get("headerFrom") or item.get("fromAddr"))
            text = str(item.get("text") or "")
            result.append(
                Message(
                    id=str(item.get("id") or _message_id(item.get("fromAddr"), item.get("headerSubject"), item.get("receivedAt"))),
                    provider=self.id,
                    sender_name=name,
                    sender_address=address or str(item.get("fromAddr") or ""),
                    recipient=str(item.get("toAddr") or recipient),
                    subject=str(item.get("headerSubject") or "(no subject)"),
                    intro=text,
                    text=text,
                    html=str(item.get("html") or ""),
                    created_at=_iso(item.get("receivedAt")),
                )
            )
        return result

    async def message(self, secret, token, message_id) -> Message:
        for item in await self.inbox(secret, token):
            if item.id == message_id:
                return item
        raise ProviderError("message not found", provider=self.id, status=404, permanent=True)
