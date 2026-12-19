const $ = (s) => document.querySelector(s);
const pairing = window.location.hash.slice(1);
const submitButton = $("#submitBtn");
let sessionReady = false;

function toast(text) {
  const el = $("#toast");
  el.textContent = text;
  el.classList.add("show");
  window.setTimeout(() => el.classList.remove("show"), 2200);
}

function setStatus(text, kind = "") {
  const el = $("#statusMsg");
  el.textContent = text;
  el.className = "openlist-status" + (kind ? " " + kind : "");
}

async function request(path, payload) {
  const res = await fetch(path, {
    method: "POST",
    cache: "no-store",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ ...payload, pairing })
  });
  const data = await res.json();
  if (res.status === 403) sessionReady = false;
  if (!res.ok || data.ok === false) throw new Error(data.error || "请求失败");
  return data;
}

async function checkSession() {
  if (!/^[a-f0-9]{32}$/.test(pairing)) {
    setStatus("请在电视的账号窗口打开扫码登录并扫码", "err");
    return;
  }
  try {
    await request("/api/v1/igeba/login/session");
    sessionReady = true;
    submitButton.disabled = false;
    setStatus("已连接电视，请输入账号密码", "ok");
  } catch (err) {
    setStatus(err.message || "二维码已失效，请在电视上重新打开", "err");
  }
}

$("#loginForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  if (!sessionReady) return;
  const account = $("#account").value.trim();
  const password = $("#password").value;
  if (!account || !password) {
    setStatus("请输入账号和密码", "err");
    return;
  }
  submitButton.disabled = true;
  submitButton.textContent = "正在登录…";
  setStatus("正在通知电视登录 i歌霸…");
  try {
    const data = await request("/api/v1/igeba/login", {
      account,
      password,
      remember: $("#remember").checked
    });
    sessionReady = false;
    window.history.replaceState(null, "", window.location.pathname);
    $("#password").value = "";
    setStatus(data.message || "登录成功", "ok");
    toast(data.message || "电视端登录成功");
  } catch (err) {
    setStatus(err.message || "登录失败", "err");
    toast(err.message || "登录失败");
  } finally {
    submitButton.disabled = !sessionReady;
    submitButton.textContent = "登录到电视";
  }
});

checkSession();
