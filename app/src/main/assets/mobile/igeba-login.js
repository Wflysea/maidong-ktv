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

// 手机端直接跨域登录 i歌霸：电视网络连不上 app.ige8.net，但手机可以。
// 接口返回 Access-Control-Allow-Origin:*，UserKey 在响应体内可读（不依赖 Cookie）。
async function loginToIgeba(account, password) {
  const params = JSON.stringify({
    UserName: account,
    Password: password,
    ExeInfos: JSON.stringify({ MaidongKTV: "3.1.3" }),
    EnvInfos: JSON.stringify({ Os: "Android" }),
    PlayerInfos: "{}",
    ReferId: 0
  });
  const form = "VER=10.0&CMD=DO_LOGIN&PARAMS=" + encodeURIComponent(params);
  const res = await fetch("http://app.ige8.net/telnet.php", {
    method: "POST",
    cache: "no-store",
    headers: { "Content-Type": "application/x-www-form-urlencoded; charset=UTF-8" },
    body: form
  });
  if (!res.ok) throw new Error("连接 i歌霸失败（HTTP " + res.status + "），请检查手机网络");
  const data = await res.json();
  if (Number(data.Code) <= 0) throw new Error(data.Reason || "账号或密码不正确");
  const userId = data.UserInfo && Number(data.UserInfo.UserId);
  const nickname = (data.UserInfo && data.UserInfo.NickName) || "i歌霸用户";
  const userKey = data.UserKey || "";
  if (!userId || userId <= 0) throw new Error("登录响应缺少账号信息");
  if (!userKey) throw new Error("登录响应缺少 UserKey，请重试");
  return { userId, nickname, userKey };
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
  setStatus("正在用手机网络登录 i歌霸…");
  try {
    // 第一步：手机跨域登录 i歌霸，拿到 UserKey
    const cred = await loginToIgeba(account, password);
    setStatus("已登录，正在下发到电视…");
    // 第二步：把 UserKey 下发给电视，电视直接导入会话
    const data = await request("/api/v1/igeba/login", {
      userId: cred.userId,
      nickname: cred.nickname,
      userKey: cred.userKey,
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
