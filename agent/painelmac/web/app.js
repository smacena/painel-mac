"use strict";
/* Painel web do Painel Mac: sem CDN, sem framework (seção 11). */

const TOKEN_KEY = "painelmac_token";
const RECONNECT_DELAYS = [1000, 2000, 4000, 8000, 15000];
/* 4429 (rate limit) e 1013 (conexões demais): esperar bem mais antes de
   tentar de novo, senão a reconexão só alimenta o bloqueio. */
const LONG_RECONNECT_DELAY = 60000;

/* ---------- formatação pt-BR (seção 8.1) ---------- */
const format = {
  percent(value) {
    return Math.round(value) + "%";
  },
  percentDecimal(value) {
    return value.toFixed(1).replace(".", ",") + "%";
  },
  bytes(value) {
    const units = ["B", "KB", "MB", "GB", "TB"];
    let size = value;
    let unit = 0;
    while (size >= 1024 && unit < units.length - 1) {
      size /= 1024;
      unit += 1;
    }
    const text = unit === 0 ? String(Math.round(size)) : size.toFixed(1).replace(".", ",");
    return text + " " + units[unit];
  },
  rate(bytesPerSecond) {
    return format.bytes(bytesPerSecond) + "/s";
  },
  duration(seconds) {
    const days = Math.floor(seconds / 86400);
    const hours = Math.floor((seconds % 86400) / 3600);
    const minutes = Math.floor((seconds % 3600) / 60);
    if (days > 0) return days + " d " + hours + " h";
    if (hours > 0) return hours + " h " + minutes + " min";
    return minutes + " min";
  },
  batteryLabel(battery) {
    if (!battery) return "";
    if (battery.plugged) return battery.percent >= 99 ? "Carregada" : "Na tomada";
    if (battery.secs_left === null || battery.secs_left === undefined) return "Calculando…";
    return format.duration(battery.secs_left) + " restantes";
  },
  relativeTime(iso) {
    const diff = Math.max(0, (Date.now() - new Date(iso).getTime()) / 1000);
    if (diff < 60) return "agora";
    if (diff < 3600) return Math.floor(diff / 60) + " min";
    if (diff < 86400) return Math.floor(diff / 3600) + " h";
    return "ontem";
  },
};

/* Cores dos medidores (seção 8.2). */
function gaugeColor(percent, isBattery, plugged) {
  if (isBattery) {
    if (plugged) return "var(--green)";
    if (percent <= 10) return "var(--red)";
    if (percent <= 25) return "var(--yellow)";
    return "var(--green)";
  }
  if (percent >= 90) return "var(--red)";
  if (percent >= 70) return "var(--yellow)";
  return "var(--green)";
}

function gaugeSvg(percent, color) {
  const clamped = Math.max(0, Math.min(100, percent));
  const radius = 42;
  const circumference = 2 * Math.PI * radius * 0.75; /* arco de 270 graus */
  const filled = (circumference * clamped) / 100;
  return (
    '<svg viewBox="0 0 100 100" width="96" height="96" role="img">' +
    '<circle cx="50" cy="50" r="' + radius + '" fill="none" stroke="var(--border)"' +
    ' stroke-width="10" stroke-dasharray="' + circumference + ' 999"' +
    ' transform="rotate(135 50 50)" stroke-linecap="round"/>' +
    '<circle cx="50" cy="50" r="' + radius + '" fill="none" stroke="' + color + '"' +
    ' stroke-width="10" stroke-dasharray="' + filled + ' 999"' +
    ' transform="rotate(135 50 50)" stroke-linecap="round"/>' +
    "</svg>"
  );
}

/* ---------- API ---------- */
const api = {
  token() {
    return localStorage.getItem(TOKEN_KEY) || "";
  },
  async request(path, options) {
    const opts = options || {};
    /* Captura o token DESTA requisição: um 401 atrasado (requisição feita
       com o token antigo, respondida depois de um novo pareamento) não
       pode apagar o token novo nem derrubar o dashboard atual. */
    const requestToken = api.token();
    opts.headers = Object.assign({}, opts.headers, {
      Authorization: "Bearer " + requestToken,
    });
    const response = await fetch(path, opts);
    if (response.status === 401) {
      if (requestToken && api.token() === requestToken) {
        localStorage.removeItem(TOKEN_KEY);
        showPairing("Token inválido. Pareie de novo com um código novo.");
      }
      throw new Error("unauthorized");
    }
    return response;
  },
  async json(path) {
    const response = await api.request(path);
    if (!response.ok) throw new Error("http " + response.status);
    return response.json();
  },
};

/* ---------- estado da tela ---------- */
const el = (id) => document.getElementById(id);
const historyPoints = []; /* {cpu, mem} para o gráfico */
let socket = null;
let reconnectAttempt = 0;
let reconnectTimer = null;
let clipboardEnabled = false;
let thumbUrls = []; /* object URLs das miniaturas, revogadas ao recarregar */
/* O que já carregou com sucesso nesta sessão de pareamento. Se a primeira
   carga falhar (rede oscilando), a reconexão do WebSocket refaz só o que
   falta — sem isso o painel ficava sem nome/clipboard até recarregar. */
let infoLoaded = false;
let historyLoaded = false;
let clipboardLoaded = false;
let dashboardDataLoading = false;
/* Geração da lista do clipboard: cada loadClipboard invalida o anterior.
   Resposta atrasada de uma geração velha não sobrescreve a lista nova nem
   revoga/registra object URLs fora de hora. */
let clipboardGeneration = 0;

function resetDashboardData() {
  infoLoaded = false;
  historyLoaded = false;
  clipboardLoaded = false;
  clipboardEnabled = false;
  clipboardGeneration += 1;
}

function setConnection(state, label) {
  const chip = el("conn-state");
  chip.textContent = label;
  chip.className = "chip " + (state === "on" ? "chip-on" : state === "wait" ? "chip-wait" : "chip-off");
}

function clearReconnectTimer() {
  if (reconnectTimer !== null) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
}

function closeSocket() {
  if (socket) {
    const old = socket;
    socket = null;
    old.onopen = null;
    old.onmessage = null;
    old.onclose = null;
    old.onerror = null;
    old.close();
  }
}

function showPairing(message) {
  el("pair-card").hidden = false;
  el("dashboard").hidden = true;
  setConnection("off", "Token inválido");
  if (message) el("pair-error").textContent = message;
  /* Sem timer/socket pendentes: nada reconecta por trás do pareamento. */
  clearReconnectTimer();
  closeSocket();
  reconnectAttempt = 0;
  resetDashboardData();
}

function showDashboard() {
  el("pair-card").hidden = true;
  el("dashboard").hidden = false;
}

/* ---------- renderização ---------- */
function renderGauge(id, valueId, percent, isBattery, plugged) {
  el(id).innerHTML = gaugeSvg(percent, gaugeColor(percent, isBattery, plugged));
  el(valueId).textContent = format.percent(percent);
}

function renderStats(data) {
  renderGauge("gauge-cpu", "value-cpu", data.cpu.percent, false, false);
  renderGauge("gauge-mem", "value-mem", data.memory.percent, false, false);
  const primary = data.disks.find((d) => d.primary) || data.disks[0];
  if (primary) renderGauge("gauge-disk", "value-disk", primary.percent, false, false);
  if (data.battery) {
    el("battery-card").hidden = false;
    renderGauge("gauge-battery", "value-battery", data.battery.percent, true, data.battery.plugged);
    el("battery-label").textContent = format.batteryLabel(data.battery);
  } else {
    el("battery-card").hidden = true;
  }
  el("net-down").textContent = format.rate(data.network.download_bps);
  el("net-up").textContent = format.rate(data.network.upload_bps);
  el("uptime").textContent = format.duration(data.uptime_seconds);
  el("swap").textContent =
    format.bytes(data.memory.swap_used) + " de " + format.bytes(data.memory.swap_total) +
    " (" + format.percentDecimal(data.memory.swap_percent) + ")";
  el("load").textContent = data.cpu.load_avg.map((v) => v.toFixed(2).replace(".", ",")).join(" · ");

  const volumes = el("volumes");
  volumes.innerHTML = "";
  data.disks.forEach((disk) => {
    const item = document.createElement("li");
    const title = document.createElement("div");
    title.textContent =
      disk.label + " (" + disk.mount + ")" + (disk.primary ? " · principal" : "") +
      " — " + format.bytes(disk.used) + " de " + format.bytes(disk.total) +
      ", " + format.bytes(disk.free) + " livres (" + format.percentDecimal(disk.percent) + ")";
    const bar = document.createElement("div");
    bar.className = "bar";
    const fill = document.createElement("div");
    fill.style.width = Math.min(100, disk.percent) + "%";
    fill.style.background = gaugeColor(disk.percent, false, false);
    bar.appendChild(fill);
    item.appendChild(title);
    item.appendChild(bar);
    volumes.appendChild(item);
  });

  historyPoints.push({ cpu: data.cpu.percent, mem: data.memory.percent });
  if (historyPoints.length > 300) historyPoints.shift();
  drawChart();
}

function drawChart() {
  const canvas = el("chart");
  const ctx = canvas.getContext("2d");
  const width = canvas.width;
  const height = canvas.height;
  ctx.clearRect(0, 0, width, height);
  const style = getComputedStyle(document.documentElement);
  ctx.strokeStyle = style.getPropertyValue("--border");
  ctx.lineWidth = 1;
  [25, 50, 75].forEach((pct) => {
    const y = height - (pct / 100) * height;
    ctx.beginPath();
    ctx.moveTo(0, y);
    ctx.lineTo(width, y);
    ctx.stroke();
  });
  const series = [
    { key: "cpu", color: style.getPropertyValue("--cpu") },
    { key: "mem", color: style.getPropertyValue("--mem") },
  ];
  series.forEach(({ key, color }) => {
    if (historyPoints.length < 2) return;
    ctx.strokeStyle = color;
    ctx.lineWidth = 2;
    ctx.beginPath();
    historyPoints.forEach((point, index) => {
      const x = (index / (historyPoints.length - 1)) * width;
      const y = height - (Math.min(100, point[key]) / 100) * height;
      if (index === 0) ctx.moveTo(x, y);
      else ctx.lineTo(x, y);
    });
    ctx.stroke();
  });
}

/* ---------- área de transferência ---------- */
async function copyText(text, button) {
  let ok = false;
  if (navigator.clipboard && navigator.clipboard.writeText) {
    try {
      await navigator.clipboard.writeText(text);
      ok = true;
    } catch (err) {
      ok = false;
    }
  }
  if (!ok) {
    /* HTTP na rede local costuma bloquear navigator.clipboard. */
    const area = document.createElement("textarea");
    area.value = text;
    area.style.position = "fixed";
    area.style.opacity = "0";
    document.body.appendChild(area);
    area.select();
    try {
      ok = document.execCommand("copy");
    } catch (err) {
      ok = false;
    }
    document.body.removeChild(area);
  }
  button.textContent = ok ? "Copiado!" : "Não foi possível copiar";
  setTimeout(() => { button.textContent = "Copiar"; }, 2000);
}

function showClipError(message) {
  el("clip-error").textContent = message;
}

async function loadClipboard() {
  if (!clipboardEnabled) return;
  const generation = ++clipboardGeneration;
  const isCurrent = () => generation === clipboardGeneration;
  let data;
  try {
    data = await api.json("/api/v1/clipboard?limit=50");
  } catch (err) {
    /* 401 já removeu o token e voltou ao pareamento; o resto é avisado.
       Geração velha não mostra erro por cima da lista nova. */
    if (isCurrent() && api.token()) {
      showClipError("Não foi possível atualizar a lista. Confira a rede.");
    }
    return;
  }
  if (!isCurrent()) return; /* outra carga começou depois: esta é velha */
  clipboardLoaded = true;
  showClipError("");
  thumbUrls.forEach((url) => URL.revokeObjectURL(url));
  thumbUrls = [];
  const list = el("clip-list");
  list.innerHTML = "";
  el("clip-empty").hidden = data.items.length > 0;
  data.items.forEach((item) => {
    const li = document.createElement("li");
    li.className = "clip-item";
    if (item.kind === "image") {
      const img = document.createElement("img");
      img.className = "clip-thumb";
      img.alt = "Imagem copiada no Mac";
      api.request("/api/v1/clipboard/" + item.id + "/thumbnail")
        .then((response) => {
          if (!response.ok) throw new Error("http " + response.status);
          return response.blob();
        })
        .then((blob) => {
          const url = URL.createObjectURL(blob);
          if (!isCurrent()) {
            /* Lista já foi substituída: revoga já, sem registrar na
               lista nova (senão revogaria a miniatura errada depois). */
            URL.revokeObjectURL(url);
            return;
          }
          thumbUrls.push(url);
          img.src = url;
        })
        .catch(() => {
          if (!isCurrent()) return;
          img.remove();
          if (api.token()) showClipError("Não foi possível carregar uma miniatura.");
        });
      li.appendChild(img);
    } else {
      const preview = document.createElement("div");
      preview.className = "clip-preview";
      preview.textContent = item.preview;
      li.appendChild(preview);
    }
    const meta = document.createElement("div");
    meta.className = "clip-meta";
    meta.textContent =
      format.relativeTime(item.ts) +
      (item.source_app ? " · " + item.source_app : "") +
      " · " + format.bytes(item.size);
    li.appendChild(meta);
    const buttons = document.createElement("div");
    buttons.className = "clip-buttons";
    if (item.kind === "image") {
      const download = document.createElement("a");
      download.className = "download";
      download.textContent = "Baixar imagem";
      download.download = "imagem-mac-" + item.id + ".png";
      download.href = "#";
      download.addEventListener("click", async (event) => {
        event.preventDefault();
        try {
          const response = await api.request("/api/v1/clipboard/" + item.id + "/image");
          if (!response.ok) throw new Error("http " + response.status);
          const blob = await response.blob();
          const url = URL.createObjectURL(blob);
          const link = document.createElement("a");
          link.href = url;
          link.download = download.download;
          document.body.appendChild(link);
          link.click();
          link.remove();
          /* Revogar na hora pode cancelar o download em alguns navegadores. */
          setTimeout(() => URL.revokeObjectURL(url), 4000);
        } catch (err) {
          if (api.token()) showClipError("Não foi possível baixar a imagem.");
        }
      });
      buttons.appendChild(download);
    } else {
      const copy = document.createElement("button");
      copy.type = "button";
      copy.textContent = "Copiar";
      copy.addEventListener("click", async () => {
        /* Nunca colar a prévia: ela é achatada (quebras de linha viram
           espaço) e pode estar truncada. Busca sempre o texto completo;
           se a busca falhar, avisa em vez de colar a prévia. */
        copy.disabled = true;
        try {
          const full = await api.json("/api/v1/clipboard/" + item.id);
          await copyText(full.text, copy);
        } catch (err) {
          if (api.token()) {
            copy.textContent = "Não foi possível copiar";
            setTimeout(() => { copy.textContent = "Copiar"; }, 2000);
          }
        } finally {
          copy.disabled = false;
        }
      });
      buttons.appendChild(copy);
    }
    const remove = document.createElement("button");
    remove.type = "button";
    remove.textContent = "Apagar";
    remove.addEventListener("click", async () => {
      remove.disabled = true;
      try {
        const response = await api.request("/api/v1/clipboard/" + item.id, { method: "DELETE" });
        if (!response.ok) throw new Error("http " + response.status);
        loadClipboard();
      } catch (err) {
        if (api.token()) showClipError("Não foi possível apagar o item.");
      } finally {
        remove.disabled = false;
      }
    });
    buttons.appendChild(remove);
    li.appendChild(buttons);
    list.appendChild(li);
  });
}

/* ---------- WebSocket com reconexão 1/2/4/8/15 s ---------- */
function connectSocket() {
  /* Nunca dois timers nem dois sockets: cancela o pendente e fecha o
     anterior antes de abrir outro (ex.: parear de novo com reconexão
     agendada). */
  clearReconnectTimer();
  closeSocket();
  const scheme = location.protocol === "https:" ? "wss" : "ws";
  /* Token capturado na abertura: um fechamento 4401 atrasado deste socket
     não pode apagar um token novo de um pareamento posterior. */
  const socketToken = api.token();
  const url = scheme + "://" + location.host +
    "/api/v1/ws/stats?token=" + encodeURIComponent(socketToken) + "&interval_ms=1000";
  setConnection("wait", "Conectando…");
  const ws = new WebSocket(url);
  socket = ws;
  ws.onopen = () => {
    if (socket !== ws) return;
    /* Abrir não basta: o agente pode fechar logo em seguida (1013/4429).
       O backoff só zera na primeira mensagem válida (onmessage). */
    setConnection("wait", "Conectando…");
  };
  ws.onmessage = (event) => {
    if (socket !== ws) return;
    let message;
    try {
      message = JSON.parse(event.data);
    } catch (err) {
      return;
    }
    if (message.type === "stats" && message.data) {
      reconnectAttempt = 0;
      setConnection("on", "Conectado");
      renderStats(message.data);
      /* Reconectou (ou conectou) e algo da carga inicial não tinha
         carregado: refaz só o que falta (info/history/clipboard). */
      if (!infoLoaded || !historyLoaded || (clipboardEnabled && !clipboardLoaded)) {
        loadDashboardData();
      }
    }
  };
  ws.onclose = (event) => {
    if (socket !== ws) return;
    socket = null;
    if (event.code === 4401) {
      if (socketToken && api.token() === socketToken) {
        localStorage.removeItem(TOKEN_KEY);
        showPairing("Token inválido. Pareie de novo com um código novo.");
      }
      return;
    }
    let delay;
    if (event.code === 4429 || event.code === 1013) {
      /* Rate limit / conexões demais: espera longa e mantém o backoff no
         teto, para as próximas tentativas não voltarem ao ritmo rápido. */
      delay = LONG_RECONNECT_DELAY;
      reconnectAttempt = RECONNECT_DELAYS.length - 1;
      setConnection("off", event.code === 4429
        ? "Muitas tentativas. Reconectando em 1 min…"
        : "Muitas conexões abertas. Reconectando em 1 min…");
    } else {
      setConnection("off", "Reconectando…");
      delay = RECONNECT_DELAYS[Math.min(reconnectAttempt, RECONNECT_DELAYS.length - 1)];
      reconnectAttempt += 1;
    }
    const jitter = delay * (0.8 + Math.random() * 0.4);
    clearReconnectTimer();
    reconnectTimer = setTimeout(connectSocket, jitter);
  };
  ws.onerror = () => {
    if (socket === ws) ws.close();
  };
}

/* Carrega (ou recarrega) o que ainda não carregou: info, history e
   clipboard, cada um independente — a falha de um não impede os outros,
   e o que faltar é refeito na reconexão do WebSocket. */
async function loadDashboardData() {
  if (dashboardDataLoading || !api.token()) return;
  dashboardDataLoading = true;
  try {
    if (!infoLoaded) {
      try {
        const info = await api.json("/api/v1/info");
        el("machine-name").textContent = info.machine_name;
        clipboardEnabled = info.features && info.features.clipboard === "on";
        el("clipboard-card").hidden = !clipboardEnabled;
        infoLoaded = true;
      } catch (err) {
        if (!api.token()) return; /* 401 já voltou para o pareamento */
      }
    }
    if (!historyLoaded) {
      try {
        const history = await api.json("/api/v1/history?seconds=300&max_points=120");
        historyPoints.length = 0;
        history.points.forEach((point) => historyPoints.push({ cpu: point.cpu, mem: point.mem }));
        historyLoaded = true;
        drawChart();
      } catch (err) {
        if (!api.token()) return;
      }
    }
    if (infoLoaded && clipboardEnabled && !clipboardLoaded) {
      await loadClipboard();
    }
  } finally {
    dashboardDataLoading = false;
  }
}

async function startDashboard() {
  showDashboard();
  await loadDashboardData();
  if (!api.token()) return; /* 401 na carga já voltou para o pareamento */
  connectSocket();
}

/* ---------- pareamento ---------- */
el("pair-button").addEventListener("click", async () => {
  const button = el("pair-button");
  if (button.disabled) return;
  const code = el("pair-code").value.trim();
  const name = el("pair-name").value.trim() || "Navegador";
  el("pair-error").textContent = "";
  /* Trava durante o POST: clique duplo gastaria o código de uso único na
     primeira tentativa e mostraria erro na segunda. */
  button.disabled = true;
  try {
    const response = await fetch("/api/v1/pair", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ code: code, device_name: name }),
    });
    let data = null;
    try {
      data = await response.json();
    } catch (err) {
      data = null;
    }
    if (!response.ok || !data || !data.token) {
      el("pair-error").textContent =
        (data && data.error && data.error.message) || "Não foi possível parear.";
      return;
    }
    localStorage.setItem(TOKEN_KEY, data.token);
    el("machine-name").textContent = data.machine_name;
    resetDashboardData(); /* token novo: info/history/clipboard do zero */
    startDashboard();
  } catch (err) {
    el("pair-error").textContent = "Não foi possível falar com o Mac. Confira a rede.";
  } finally {
    button.disabled = false;
  }
});
el("clip-refresh").addEventListener("click", loadClipboard);
el("clip-clear").addEventListener("click", async () => {
  const button = el("clip-clear");
  button.disabled = true;
  try {
    const response = await api.request("/api/v1/clipboard", { method: "DELETE" });
    if (!response.ok) throw new Error("http " + response.status);
    loadClipboard();
  } catch (err) {
    if (api.token()) showClipError("Não foi possível apagar o histórico.");
  } finally {
    button.disabled = false;
  }
});

if (api.token()) {
  startDashboard();
} else {
  showPairing("");
  setConnection("off", "Sem pareamento");
}
