"""Backwards-compatible import shim.

The adapters were split into :mod:`platform.server.multi.providers`, one module
per provider. This module only re-exports the names the rest of the code base
used to import from here.
"""
from .providers import *  # noqa: F401,F403
from .providers import __all__  # noqa: F401
