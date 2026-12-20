"""Object storage behind a small interface: OBS in production, memory in tests."""

from __future__ import annotations

import os
import threading
from collections.abc import Mapping
from typing import Protocol


class StorageError(Exception):
    """Storage could not be reached or refused the request (the API answers 503)."""


class Storage(Protocol):
    def put(self, key: str, data: bytes) -> None: ...

    def get(self, key: str) -> bytes | None:
        """The object's bytes, or None when it does not exist."""
        ...

    def list(self, prefix: str) -> list[str]:
        """Every key under prefix, in any order."""
        ...

    def delete(self, key: str) -> None: ...

    def sign_get(self, key: str, expires_s: int) -> str:
        """A presigned GET URL for key, valid for expires_s seconds."""
        ...


class MemoryStorage:
    """In-memory storage for tests. sign_calls records every sign_get."""

    def __init__(self) -> None:
        self.objects: dict[str, bytes] = {}
        self.sign_calls: list[tuple[str, int]] = []
        self._lock = threading.Lock()

    def put(self, key: str, data: bytes) -> None:
        with self._lock:
            self.objects[key] = bytes(data)

    def get(self, key: str) -> bytes | None:
        with self._lock:
            return self.objects.get(key)

    def list(self, prefix: str) -> list[str]:
        with self._lock:
            return [k for k in self.objects if k.startswith(prefix)]

    def delete(self, key: str) -> None:
        with self._lock:
            self.objects.pop(key, None)

    def sign_get(self, key: str, expires_s: int) -> str:
        self.sign_calls.append((key, expires_s))
        return f"https://storage.invalid/{key}?expires={expires_s}"


# The SDK does not verify TLS unless given a CA file (its default is
# ssl_verify=False); Ubuntu's system bundle.
CA_BUNDLE = "/etc/ssl/certs/ca-certificates.crt"


class ObsStorage:
    """Huawei OBS through esdk-obs-python. Error texts never carry the keys."""

    PAGE = 1000

    def __init__(self, obs: Mapping[str, str], client=None) -> None:
        if client is None:
            from obs import ObsClient

            client = ObsClient(
                access_key_id=obs["OBS_AK"],
                secret_access_key=obs["OBS_SK"],
                server=obs["OBS_ENDPOINT"],
                region=obs["OBS_REGION"],
                signature="v4",
                ssl_verify=CA_BUNDLE if os.path.isfile(CA_BUNDLE) else True,
            )
        self.client = client
        self.bucket = obs["OBS_BUCKET"]

    @staticmethod
    def _check(resp, what: str):
        if resp.status >= 300:
            raise StorageError(
                f"OBS {what}: HTTP {resp.status} {resp.errorCode or ''}".strip()
            )
        return resp

    def _call(self, what: str, fn, *args, **kwargs):
        try:
            return fn(*args, **kwargs)
        except StorageError:
            raise
        # The SDK raises bare Exception subclasses of its own as well as network
        # errors; all become a 503 without their text (it may hold request data).
        except Exception as e:  # noqa: BLE001
            raise StorageError(f"OBS {what}: {type(e).__name__}") from None

    def put(self, key: str, data: bytes) -> None:
        resp = self._call("put", self.client.putContent, self.bucket, key, content=data)
        self._check(resp, "put")

    def get(self, key: str) -> bytes | None:
        resp = self._call(
            "get", self.client.getObject, self.bucket, key, loadStreamInMemory=True
        )
        if resp.status == 404:
            return None
        self._check(resp, "get")
        return bytes(resp.body.buffer)

    def list(self, prefix: str) -> list[str]:
        keys: list[str] = []
        marker = None
        while True:
            resp = self._call(
                "list",
                self.client.listObjects,
                self.bucket,
                prefix=prefix,
                marker=marker,
                max_keys=self.PAGE,
            )
            self._check(resp, "list")
            contents = resp.body.contents or []
            keys.extend(c.key for c in contents)
            if not resp.body.is_truncated or not contents:
                return keys
            marker = resp.body.next_marker or contents[-1].key

    def delete(self, key: str) -> None:
        resp = self._call("delete", self.client.deleteObject, self.bucket, key)
        self._check(resp, "delete")

    def sign_get(self, key: str, expires_s: int) -> str:
        resp = self._call(
            "sign",
            self.client.createSignedUrl,
            "GET",
            bucketName=self.bucket,
            objectKey=key,
            expires=expires_s,
        )
        return resp.signedUrl
