"""The provider contract every temporary-mail adapter implements."""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any


class ProviderError(Exception):
    """A provider rejected a request.

    `permanent` means retrying the same provider cannot help (bad key, banned
    account, unsupported operation). `retryable` means a later attempt may work.
    """

    def __init__(
        self,
        message: str,
        *,
        provider: str = "",
        status: int | None = None,
        code: str = "",
        permanent: bool = False,
        retryable: bool = False,
        retry_after: float | None = None,
    ) -> None:
        super().__init__(message)
        self.provider = provider
        self.status = status
        self.code = code
        self.permanent = permanent
        self.retryable = retryable
        self.retry_after = retry_after


@dataclass
class Domain:
    domain: str
    provider: str
    active: bool = True
    selectable: bool = True
    detail: dict[str, Any] = field(default_factory=dict)


@dataclass
class Account:
    address: str
    token: str
    provider: str
    expires_at: str | None = None
    requested_address: str | None = None
    fallback: bool = False
    detail: dict[str, Any] = field(default_factory=dict)


@dataclass
class Message:
    id: str
    provider: str
    sender_name: str
    sender_address: str
    recipient: str
    subject: str
    intro: str
    text: str
    html: str
    created_at: str
    seen: bool = False
    attachments: list[dict[str, Any]] = field(default_factory=list)

    def summary(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "from": {"name": self.sender_name, "address": self.sender_address},
            "to": [{"address": self.recipient}],
            "subject": self.subject or "(no subject)",
            "intro": self.intro[:180],
            "seen": self.seen,
            "hasAttachments": bool(self.attachments),
            "size": len(self.text.encode("utf-8")),
            "createdAt": self.created_at,
            "provider": self.provider,
        }

    def detail(self) -> dict[str, Any]:
        from .common import extract_otp

        return {
            "id": self.id,
            "from": {"name": self.sender_name, "address": self.sender_address},
            "to": [{"address": self.recipient}],
            "subject": self.subject or "(no subject)",
            "createdAt": self.created_at,
            "html": [self.html] if self.html else [],
            "text": self.text,
            "otp": extract_otp(f"{self.subject} {self.text}"),
            "hasAttachments": bool(self.attachments),
            "attachments": self.attachments,
            "provider": self.provider,
        }


class MailProvider:
    """One temporary-mail backend. Subclasses declare `id`, `name`, `docs` and `base`."""

    id: str
    name: str
    docs: str
    base: str = ""
    priority: int = 100
    requires_key: bool = False
    key_label: str = "API key"
    available: bool = True
    unavailable_reason: str = ""
    capabilities: frozenset[str] = frozenset()
    # Domains the provider is known to hand out, used to route a requested
    # address to the right provider before its live domain list is fetched.
    known_domains: tuple[str, ...] = ()

    def configured(self, secret: str | None) -> bool:
        return bool(secret) if self.requires_key else True

    async def health(self, secret: str | None) -> dict[str, Any]:
        raise NotImplementedError

    async def domains(self, secret: str | None) -> list[Domain]:
        return []

    async def create(
        self,
        secret: str | None,
        *,
        address: str | None = None,
        domain: str | None = None,
        local: str | None = None,
        password: str | None = None,
    ) -> Account:
        raise NotImplementedError

    async def inbox(self, secret: str | None, token: str) -> list[Message]:
        raise NotImplementedError

    async def message(self, secret: str | None, token: str, message_id: str) -> Message:
        raise NotImplementedError

    async def mark_seen(self, secret: str | None, token: str, message_id: str) -> None:
        return None

    async def delete_message(self, secret: str | None, token: str, message_id: str) -> None:
        raise ProviderError(
            "provider does not delete individual messages",
            provider=self.id,
            permanent=True,
            code="unsupported",
        )

    async def delete_account(self, secret: str | None, token: str) -> None:
        raise ProviderError(
            "provider does not delete mailboxes through its API",
            provider=self.id,
            permanent=True,
            code="unsupported",
        )

    def info(self, secret: str | None = None) -> dict[str, Any]:
        return {
            "id": self.id,
            "name": self.name,
            "docs": self.docs,
            "base": self.base,
            "priority": self.priority,
            "requiresKey": self.requires_key,
            "keyLabel": self.key_label,
            "configured": self.configured(secret),
            "available": self.available,
            "unavailableReason": self.unavailable_reason,
            "capabilities": sorted(self.capabilities),
            "knownDomains": list(self.known_domains),
        }


# Backwards-compatible name used across the engine and tests.
Adapter = MailProvider
