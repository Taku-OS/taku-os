"""Bounded retries for transient failures while fetching pinned build inputs.

Callers must still validate the returned bytes before saving or using them.
"""
import time
import urllib.error
import urllib.request


def download(url, *, timeout=30, attempts=4):
    if attempts < 1:
        raise ValueError('attempts must be positive')
    for attempt in range(attempts):
        delay = min(2 ** attempt, 30)
        try:
            with urllib.request.urlopen(url, timeout=timeout) as response:
                return response.read()
        except urllib.error.HTTPError as error:
            error.close()
            if error.code not in (408, 429, 500, 502, 503, 504):
                raise
            retry_after = error.headers.get('Retry-After', '') if error.headers else ''
            if retry_after.isdecimal():
                delay = min(max(delay, int(retry_after)), 30)
            if attempt == attempts - 1:
                raise
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            if attempt == attempts - 1:
                raise
        time.sleep(delay)
