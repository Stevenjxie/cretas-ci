"""BL-TRANSPORT-DIAG-1205: transport failures keep class/path/seq, never secrets."""
import logging

import httpx
import pytest

from blacklake.client import BlacklakeConnector
from blacklake.contracts import BlacklakeError, ENDPOINTS, Settings

FAKE_TOKEN = "fake-token-AbC123SECRET"
FAKE_PASSWORD = "fake-password-Zz9SECRET"
BODY_MARK = "fake-body-marker-QQ77"
ERRORS = [httpx.ConnectTimeout, httpx.ReadTimeout, httpx.ConnectError,
          httpx.RemoteProtocolError, httpx.ReadError]


class Co:
    def check_lease(self):
        pass

    def acquire(self, path, body, login=False):
        pass


def make(exc_cls):
    def handler(request):
        # Message deliberately embeds secrets to prove they are never echoed.
        raise exc_cls("boom %s %s %s?x=%s" % (request.url, FAKE_TOKEN, FAKE_PASSWORD, BODY_MARK),
                      request=request)
    return BlacklakeConnector(Settings("t", "f", "p", FAKE_PASSWORD), {}, Co(),
                              transport=httpx.MockTransport(handler))


@pytest.mark.parametrize("exc_cls", ERRORS)
def test_transport_error_keeps_class_path_seq_and_hides_secrets(exc_cls, caplog):
    c = make(exc_cls)
    path = ENDPOINTS["project"]
    caplog.set_level(logging.DEBUG)
    with pytest.raises(BlacklakeError) as info:
        c._send(path, {"memo": BODY_MARK, "password": FAKE_PASSWORD}, FAKE_TOKEN)
    msg = str(info.value)
    assert msg.startswith("UPSTREAM_TRANSPORT_ERROR")
    assert exc_cls.__name__ in msg
    assert "path=" + path in msg and "req=1" in msg and "?" not in msg
    assert isinstance(info.value.__cause__, exc_cls)
    logged = "\n".join(r.getMessage() for r in caplog.records)
    assert "blacklake_transport_error" in logged and exc_cls.__name__ in logged
    assert "path=" + path in logged and "req=1" in logged and "at=" in logged
    for text in (msg, logged):
        for secret in (FAKE_TOKEN, FAKE_PASSWORD, BODY_MARK):
            assert secret not in text


def test_request_sequence_counts_across_requests():
    c = make(httpx.ReadTimeout)
    for expected in (1, 2, 3):
        with pytest.raises(BlacklakeError) as info:
            c._send(ENDPOINTS["project"], {}, FAKE_TOKEN)
        assert "req=%d" % expected in str(info.value)
