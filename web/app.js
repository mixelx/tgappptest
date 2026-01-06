/* global Telegram, TON_CONNECT_UI */

const $ = (id) => document.getElementById(id);

const state = {
  userId: "demo",
  config: null,
  serverState: null,
  lastTopup: null, // {asset, amountNano, txRef}
  tonConnectUI: null,
  wallet: null,
};

function isTelegramWebApp() {
  return typeof Telegram !== "undefined" && Telegram.WebApp;
}

function initTelegram() {
  if (!isTelegramWebApp()) {
    $("tgHint").textContent = "Открыто вне Telegram. Для полного UX откройте как Mini App.";
    return;
  }

  const tg = Telegram.WebApp;
  try {
    tg.ready();
    tg.expand();
  } catch (_) {}

  document.body.classList.add("tg");

  const u = tg.initDataUnsafe && tg.initDataUnsafe.user ? tg.initDataUnsafe.user : null;
  if (u && u.id) state.userId = String(u.id);

  const meta = [];
  meta.push(`tg: ${tg.platform || "?"}`);
  meta.push(`theme: ${tg.colorScheme || "?"}`);
  if (u && u.username) meta.push(`@${u.username}`);
  $("tgHint").textContent = "Работаем через Telegram WebApp API + TON Connect.";
  $("footMeta").textContent = meta.join(" · ");
}

async function apiGet(path) {
  const url = `${path}${path.includes("?") ? "&" : "?"}userId=${encodeURIComponent(state.userId)}`;
  const res = await fetch(url, { headers: { "Accept": "application/json" } });
  const text = await res.text();
  let json;
  try { json = JSON.parse(text); } catch (_) { json = { raw: text }; }
  if (!res.ok) throw Object.assign(new Error("API error"), { status: res.status, body: json });
  return json;
}

async function apiPost(path, body) {
  const url = `${path}${path.includes("?") ? "&" : "?"}userId=${encodeURIComponent(state.userId)}`;
  const res = await fetch(url, {
    method: "POST",
    headers: { "Content-Type": "application/json", "Accept": "application/json" },
    body: JSON.stringify(body || {}),
  });
  const text = await res.text();
  let json;
  try { json = JSON.parse(text); } catch (_) { json = { raw: text }; }
  if (!res.ok) throw Object.assign(new Error("API error"), { status: res.status, body: json });
  return json;
}

function nanoFromInput(value) {
  const v = Number(value);
  if (!Number.isFinite(v) || v <= 0) return 0;
  return Math.round(v * 1e9);
}

function prettyFromNano(nano) {
  const v = Number(nano) / 1e9;
  if (!Number.isFinite(v)) return "0";
  return v.toLocaleString("ru-RU", { maximumFractionDigits: 9 });
}

function shortAddr(a) {
  if (!a) return "";
  if (a.length <= 14) return a;
  return `${a.slice(0, 6)}…${a.slice(-6)}`;
}

function setStatus(el, text, kind) {
  el.textContent = text || "";
  if (!kind) return;
  // минимально: пометим префиксом
  if (kind === "ok") el.textContent = `OK: ${text}`;
  if (kind === "err") el.textContent = `ERR: ${text}`;
}

function updateBalances() {
  const st = state.serverState;
  if (!st || !st.balances) return;
  $("balTon").textContent = prettyFromNano(st.balances.TON?.nano || 0);
  $("balUsdt").textContent = prettyFromNano(st.balances.USDT?.nano || 0);
}

async function refreshAll() {
  state.config = await apiGet("/api/config");
  state.serverState = await apiGet("/api/state");
  updateBalances();
  const walletText = state.wallet ? `подключён: ${shortAddr(state.wallet.account?.address)}` : "не подключён";
  $("walletState").textContent = walletText;
}

function initTabs() {
  const tabs = Array.from(document.querySelectorAll(".tab"));
  const views = {
    balance: $("view-balance"),
    coin: $("view-coin"),
    withdraw: $("view-withdraw"),
  };

  function activate(name) {
    tabs.forEach((t) => t.classList.toggle("active", t.dataset.tab === name));
    Object.entries(views).forEach(([k, v]) => v.classList.toggle("hidden", k !== name));
  }

  tabs.forEach((t) => {
    t.addEventListener("click", () => activate(t.dataset.tab));
  });
}

function initTonConnect() {
  // manifest должен быть доступен по https в проде; локально работает для разработки
  const manifestUrl = `${location.origin}/tonconnect-manifest.json`;
  state.tonConnectUI = new TON_CONNECT_UI.TonConnectUI({
    manifestUrl,
    buttonRootId: "tonConnectButton",
  });

  state.tonConnectUI.onStatusChange((wallet) => {
    state.wallet = wallet;
    $("walletState").textContent = wallet ? `подключён: ${shortAddr(wallet.account?.address)}` : "не подключён";
  });
}

async function doTopup() {
  $("btnTopup").disabled = true;
  try {
    const asset = $("topupAsset").value;
    const amountNano = nanoFromInput($("topupAmount").value);
    if (!amountNano) throw new Error("Введите сумму > 0");

    if (!state.config) state.config = await apiGet("/api/config");

    if (asset === "TON") {
      if (!state.wallet) throw new Error("Сначала подключите кошелёк");
      const validUntil = Math.floor(Date.now() / 1000) + 300;
      const tx = await state.tonConnectUI.sendTransaction({
        validUntil,
        messages: [
          {
            address: state.config.receiverTonAddress,
            amount: String(amountNano),
          },
        ],
      });
      const txRef = tx && tx.boc ? `boc:${String(tx.boc).slice(0, 24)}` : `sent:${Date.now()}`;
      state.lastTopup = { asset, amountNano, txRef };
      setStatus($("topupStatus"), `Транзакция отправлена. Нажмите “Я отправил — зачислить”. ref=${txRef}`, "ok");
      return;
    }

    // USDT (Jetton) в MVP: показываем подсказку и даём подтвердить вручную.
    state.lastTopup = { asset, amountNano, txRef: `manual:${Date.now()}` };
    setStatus(
      $("topupStatus"),
      "USDT в MVP режиме: отправьте USDT (TON) на ваш депозитный адрес (нужно реализовать jetton transfer/проверку on-chain). После отправки нажмите “Я отправил — зачислить”.",
      "ok"
    );
  } catch (e) {
    setStatus($("topupStatus"), e.message || "Ошибка пополнения", "err");
  } finally {
    $("btnTopup").disabled = false;
  }
}

async function confirmTopup() {
  $("btnTopupConfirm").disabled = true;
  try {
    if (!state.lastTopup) throw new Error("Сначала нажмите “Пополнить”");
    const { asset, amountNano, txRef } = state.lastTopup;
    const resp = await apiPost("/api/topup/confirm", { asset, amountNano, txRef });
    state.serverState = resp.state;
    updateBalances();
    setStatus($("topupStatus"), `Зачислено (MVP). txRef=${txRef}`, "ok");
  } catch (e) {
    const msg = e?.body?.error ? `${e.body.error}` : (e.message || "Ошибка");
    setStatus($("topupStatus"), msg, "err");
  } finally {
    $("btnTopupConfirm").disabled = false;
  }
}

async function play(choice) {
  $("btnHeads").disabled = true;
  $("btnTails").disabled = true;
  try {
    const asset = $("gameAsset").value;
    const betNano = nanoFromInput($("gameBet").value);
    if (!betNano) throw new Error("Введите ставку > 0");

    const resp = await apiPost("/api/game/flip", { asset, betNano, choice });
    state.serverState = resp.state;
    updateBalances();

    const resText = resp.result === "heads" ? "Орел" : "Решка";
    if (resp.win) {
      $("gameResult").textContent = `Выпало: ${resText}. Вы выиграли ×2!`;
      setStatus($("gameStatus"), `Начислено: ${prettyFromNano(resp.payoutNano)} ${asset}`, "ok");
    } else {
      $("gameResult").textContent = `Выпало: ${resText}. Увы, не угадали.`;
      setStatus($("gameStatus"), `Списано: ${prettyFromNano(betNano)} ${asset}`, "err");
    }
  } catch (e) {
    const msg = e?.body?.error ? `${e.body.error}` : (e.message || "Ошибка");
    setStatus($("gameStatus"), msg, "err");
  } finally {
    $("btnHeads").disabled = false;
    $("btnTails").disabled = false;
  }
}

async function withdraw() {
  $("btnWithdraw").disabled = true;
  try {
    const asset = $("wdAsset").value;
    const amountNano = nanoFromInput($("wdAmount").value);
    const address = $("wdAddress").value.trim();
    if (!amountNano) throw new Error("Введите сумму > 0");
    if (!address) throw new Error("Введите адрес");

    const resp = await apiPost("/api/withdraw", { asset, amountNano, address });
    state.serverState = resp.state;
    updateBalances();
    setStatus($("wdStatus"), `Заявка создана: ${resp.requestId}`, "ok");
  } catch (e) {
    const msg = e?.body?.error ? `${e.body.error}` : (e.message || "Ошибка");
    setStatus($("wdStatus"), msg, "err");
  } finally {
    $("btnWithdraw").disabled = false;
  }
}

function bindUi() {
  $("btnReload").addEventListener("click", () => refreshAll().catch(() => {}));
  $("btnTopup").addEventListener("click", () => doTopup());
  $("btnTopupConfirm").addEventListener("click", () => confirmTopup());
  $("btnHeads").addEventListener("click", () => play("heads"));
  $("btnTails").addEventListener("click", () => play("tails"));
  $("btnWithdraw").addEventListener("click", () => withdraw());
}

async function main() {
  initTelegram();
  initTabs();
  initTonConnect();
  bindUi();
  await refreshAll();
}

main().catch((e) => {
  console.error(e);
  $("tgHint").textContent = "Ошибка инициализации. Откройте консоль.";
});



