"""Contratos em ``contracts/`` validados contra os modelos Pydantic.

Os JSON são exemplos do que o agente realmente envia (com ``null`` e float
onde o agente manda ``null`` e float). Se um exemplo divergir do modelo, ou
um arquivo novo aparecer sem modelo correspondente, o teste falha — é o que
impede o contrato de apodrecer em silêncio e quebrar o app Android.
"""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

import pytest
from pydantic import BaseModel, TypeAdapter

from painelmac.models import (
    ClipboardItemFull,
    ClipboardListResponse,
    DeviceInfo,
    ErrorResponse,
    HealthResponse,
    HistoryResponse,
    InfoResponse,
    PairRequest,
    PairResponse,
    ProcessesResponse,
    StatsResponse,
)

CONTRACTS_DIR = Path(__file__).resolve().parents[2] / "contracts"

# arquivo -> modelo que o agente usa para produzir/consumir aquele JSON
MODELS: dict[str, type[BaseModel]] = {
    "health.json": HealthResponse,
    "info.json": InfoResponse,
    "stats.json": StatsResponse,
    "history.json": HistoryResponse,
    "processes.json": ProcessesResponse,
    "pair_request.json": PairRequest,
    "pair_response.json": PairResponse,
    "clipboard_list.json": ClipboardListResponse,
    "clipboard_item.json": ClipboardItemFull,
    "clipboard_image_item.json": ClipboardItemFull,
    "error.json": ErrorResponse,
}


def load(name: str) -> Any:
    return json.loads((CONTRACTS_DIR / name).read_text(encoding="utf-8"))


def test_todo_contrato_tem_modelo_e_vice_versa() -> None:
    on_disk = {path.name for path in CONTRACTS_DIR.glob("*.json")}
    # devices.json é uma lista (validada à parte), ws_stats_message.json é
    # o envelope do WebSocket e secret_cases.json são os casos do filtro
    # de segredos (validados em test_clipboard_filter.py, R7-2); todos os
    # demais precisam estar em MODELS.
    assert on_disk == set(MODELS) | {
        "devices.json", "ws_stats_message.json", "secret_cases.json",
    }


@pytest.mark.parametrize("name,model", sorted(MODELS.items()))
def test_contrato_valida_contra_o_modelo(name: str, model: type[BaseModel]) -> None:
    parsed = model.model_validate(load(name))
    # Ida e volta: nenhum campo do exemplo pode sumir na serialização
    # (campo inventado no exemplo, fora do modelo, aparece aqui).
    assert parsed.model_dump(mode="json") == load(name)


def test_devices_eh_lista_de_device_info() -> None:
    devices = TypeAdapter(list[DeviceInfo]).validate_python(load("devices.json"))
    assert [device.model_dump(mode="json") for device in devices] == load("devices.json")
    # last_seen pode ser null (aparelho pareado que nunca acessou).
    assert any(device.last_seen is None for device in devices)


def test_ws_stats_message_completo() -> None:
    message = load("ws_stats_message.json")
    assert message["type"] == "stats"
    # data é o objeto inteiro de /stats, não um recorte.
    stats = StatsResponse.model_validate(message["data"])
    assert stats.model_dump(mode="json") == message["data"]


def test_aggregate_seconds_eh_float_no_json() -> None:
    # Regressão da auditoria: o agente envia 2.0 (float). Se o exemplo voltar
    # a ser inteiro, o DTO Android pode voltar a ser Int e quebrar em runtime.
    for name, data in (("stats.json", load("stats.json")),
                       ("ws_stats_message.json", load("ws_stats_message.json")["data"])):
        seconds = data["aggregate"]["seconds"]
        assert isinstance(seconds, float), f"{name}: aggregate.seconds deve ser float"


def test_nulls_reais_aparecem_nos_exemplos() -> None:
    processes = load("processes.json")["processes"]
    assert any(process["user"] is None for process in processes)
    assert load("clipboard_item.json")["image"] is None
    assert load("clipboard_image_item.json")["image"]["mime"] == "image/png"
    items = load("clipboard_list.json")["items"]
    assert any(item["image"] is None for item in items)
    assert any(item["image"] is not None for item in items)
    assert load("ws_stats_message.json")["data"]["battery"] is None
