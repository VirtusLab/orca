"""Duration strings for config files.

Our services' config loaders call this module to read timeout and retry
settings written as duration strings, for example ``timeout = 1h30m``.
Values are whole seconds, from 0 (which callers treat as "disabled") up to
a few days.

Public API:

parse_duration(text) -> int
    Returns the number of seconds in ``text``. ``text`` is one or more
    ``<number><unit>`` parts, units in the order d, h, m, s, each at most
    once, with no spaces: ``"0s"``, ``"45s"``, ``"90m"``, ``"1h30m"``,
    ``"2d12h"``. Raises ValueError for anything else, including ``""``,
    ``"1.5h"``, ``"-5s"``, ``"30"`` and ``"1H"``.
"""
import re

__all__ = ["parse_duration"]

_UNITS = {"d": 86400, "h": 3600, "m": 60, "s": 1}
_PATTERN = re.compile(r"(?:(\d+)d)?(?:(\d+)h)?(?:(\d+)m)?(?:(\d+)s)?")


def parse_duration(text):
    match = _PATTERN.fullmatch(text)
    if not text or match is None:
        raise ValueError(f"invalid duration: {text!r}")
    return sum(
        int(value) * seconds
        for value, seconds in zip(match.groups(), _UNITS.values())
        if value is not None
    )
