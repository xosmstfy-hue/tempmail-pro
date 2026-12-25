"""Temporary-mail providers, one module per service.

Every adapter implements :class:`~.base.MailProvider`; the transport in
:mod:`.http` applies the same timeout and retry policy to all of them.
"""
from .base import Account, Adapter, Domain, MailProvider, Message, ProviderError
from .dropmail import DropMailAdapter
from .guerrilla import GuerrillaAdapter
from .http import HttpAdapter, HttpMailProvider, RETRY_DELAYS
from .linshi import LinshiAdapter
from .mailsac import MailsacAdapter
from .mailslurp import MailSlurpAdapter
from .mailtm import MailTmAdapter
from .temp_mail_org import TempMailOrgAdapter
from .temp_mail_plus import TempMailPlusAdapter
from .tempfastmail import TempFastMailAdapter
from .tempinboxtool import TempInboxToolAdapter
from .tempm_email import TempmEmailAdapter
from .tempmail_fish import TempMailFishAdapter
from .tempmail_lol import TempMailLolAdapter
from .unavailable import UnavailableAdapter
from .yelmail import YelMailAdapter

__all__ = [
    "Account",
    "Adapter",
    "Domain",
    "MailProvider",
    "Message",
    "ProviderError",
    "HttpAdapter",
    "HttpMailProvider",
    "RETRY_DELAYS",
    "TempmEmailAdapter",
    "TempFastMailAdapter",
    "DropMailAdapter",
    "LinshiAdapter",
    "MailTmAdapter",
    "TempMailLolAdapter",
    "TempMailPlusAdapter",
    "TempInboxToolAdapter",
    "YelMailAdapter",
    "TempMailFishAdapter",
    "MailsacAdapter",
    "GuerrillaAdapter",
    "MailSlurpAdapter",
    "TempMailOrgAdapter",
    "UnavailableAdapter",
]
