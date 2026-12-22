"""Helpers compartilhados dos testes (app isolado, pareamento, leitor falso)."""

from painelmac.config import load_config
from painelmac.demo import DemoCollector
from painelmac.devices import PairingManager
from painelmac.server import create_app


def make_app(tmp_path, monkeypatch, clipboard=False, images=False, reader=None,
             demo=False):
    """App com PAINELMAC_HOME isolado e coletor de demonstração."""
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_NO_MDNS", "1")
    config = load_config()
    config.clipboard.enabled = clipboard
    config.clipboard.images.enabled = images
    return create_app(
        config=config, collector=DemoCollector(seed=11),
        clipboard_reader=reader, enable_mdns=False, demo=demo,
    )


def pair_token(client):
    """Pareia um aparelho de teste e devolve o token."""
    code, _ = PairingManager().create_code()
    response = client.post("/api/v1/pair", json={"code": code, "device_name": "Teste"})
    assert response.status_code == 200, response.text
    return response.json()["token"]


class FakeReader:
    """Leitor falso da área de transferência (sem macOS).

    Superconjunto dos leitores que viviam duplicados nos arquivos de
    regressão: falha transitória, mudança durante a leitura, leitura
    bloqueada (zumbi), callback no meio da leitura e acesso negado.
    """

    def __init__(self):
        self._count = 0
        self._types = []
        self._text = None
        self._image = None
        self.fail = False
        self.change_during_read = False
        self.block_read = None  # threading.Event: read_text espera nele
        self.access = "unknown"
        self.on_read_text = None

    def copy_text(self, text, types=None):
        self._count += 1
        self._text = text
        self._types = types or ["public.utf8-plain-text"]

    def copy_image(self, data, image_format="png", types=None):
        self._count += 1
        self._image = (data, image_format)
        self._types = types or [f"public.{image_format}"]

    def copy_image_and_text(self, data, text):
        self._count += 1
        self._image = (data, "png")
        self._text = text
        self._types = ["public.png", "public.utf8-plain-text"]

    def change_count(self):
        if self.fail:
            raise RuntimeError("indisponível")
        return self._count

    def types(self):
        return list(self._types)

    def read_text(self):
        if self.block_read is not None:
            self.block_read.wait(timeout=10)
        if self.on_read_text is not None:
            self.on_read_text()
        if self.change_during_read:
            self._count += 1
            self._text = "conteúdo novo"
        return self._text

    def read_image(self):
        return self._image

    def frontmost_app(self):
        return "Safari", "com.apple.Safari"

    def access_behavior(self):
        return self.access

    def update_config(self, config):
        pass
