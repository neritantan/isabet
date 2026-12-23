"""ObsStorage against a fake ObsClient: no network."""

from types import SimpleNamespace as NS

import pytest
from isabet_cloud_api.storage import ObsStorage, StorageError

OBS = {
    "OBS_AK": "AK-not-real",
    "OBS_SK": "SK-not-real",
    "OBS_ENDPOINT": "https://obs.invalid",
    "OBS_BUCKET": "bucket",
    "OBS_REGION": "tr-west-1",
}


def resp(status=200, body=None, code=None):
    return NS(status=status, body=body, errorCode=code)


class FakeObs:
    def __init__(self):
        self.objects = {}
        self.signed = []

    def putContent(self, bucket, key, content=None):
        assert bucket == "bucket"
        self.objects[key] = content
        return resp()

    def getObject(self, bucket, key, loadStreamInMemory=False):
        assert loadStreamInMemory
        if key not in self.objects:
            return resp(404, code="NoSuchKey")
        return resp(body=NS(buffer=self.objects[key]))

    def listObjects(self, bucket, prefix=None, marker=None, max_keys=None):
        keys = sorted(k for k in self.objects if k.startswith(prefix))
        if marker:
            keys = [k for k in keys if k > marker]
        page = keys[:max_keys]
        return resp(
            body=NS(
                contents=[NS(key=k) for k in page],
                is_truncated=len(keys) > max_keys,
                next_marker=None,
            )
        )

    def deleteObject(self, bucket, key):
        self.objects.pop(key, None)
        return resp(204)

    def createSignedUrl(self, method, bucketName=None, objectKey=None, expires=300):
        self.signed.append((method, bucketName, objectKey, expires))
        return NS(signedUrl=f"https://obs.invalid/{objectKey}?sig")


@pytest.fixture
def obs():
    fake = FakeObs()
    return ObsStorage(OBS, client=fake), fake


def test_put_get_delete(obs):
    s, _ = obs
    s.put("a/b.json", b"x")
    assert s.get("a/b.json") == b"x"
    assert s.get("a/none.json") is None
    s.delete("a/b.json")
    assert s.get("a/b.json") is None


def test_list_pages(obs):
    s, fake = obs
    s.PAGE = 2
    for i in range(5):
        fake.objects[f"results/d/{i}.json"] = b""
    fake.objects["results/e/0.json"] = b""
    assert sorted(s.list("results/d/")) == [f"results/d/{i}.json" for i in range(5)]


def test_sign_get(obs):
    s, fake = obs
    assert s.sign_get("models/uc/0.1.0/uc.onnx", 900).endswith("?sig")
    assert fake.signed == [("GET", "bucket", "models/uc/0.1.0/uc.onnx", 900)]


def test_errors_carry_no_keys(obs):
    s, fake = obs
    fake.putContent = lambda *a, **k: resp(403, code="AccessDenied")
    with pytest.raises(StorageError, match="403 AccessDenied") as e:
        s.put("k", b"")
    assert "SK-not-real" not in str(e.value)

    def boom(*a, **k):
        raise ConnectionError("SK-not-real in a message")

    fake.getObject = boom
    with pytest.raises(StorageError) as e:
        s.get("k")
    assert "SK-not-real" not in str(e.value)
    assert e.value.__cause__ is None
