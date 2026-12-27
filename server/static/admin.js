(() => {
  "use strict";

  let pendingConfirmAction = null;
  let latestPublicKeyPem = "";
  let allAdminAccounts = [];
  let accountFilter = "all";
  let currentOtaState = null;
  let otaPollTimer = null;
  let otaRestartTimer = null;
  let gricPollTimer = null;
  let gricDevicePollTimer = null;
  let currentRemoteControlEnabled = false;
  let currentRequireInviteCode = true;
  let currentRunMode = "self_hosted";
  let lastDesktopNetworkState = null;

  const EMAIL_PRESET_DEFAULTS = {
    qq: { host: "smtp.qq.com", port: "465", security: "ssl" },
    outlook: { host: "smtp-mail.outlook.com", port: "587", security: "starttls" },
    custom: { host: "", port: "465", security: "ssl" },
  };
  const WIZARD_SKIP_STEP2_KEY = "lky_adm_wizard_skip_step2";
  const WIZARD_COLLAPSED_KEY = "lky_adm_wizard_collapsed";

  const PLAN_DEFAULT_DAYS = {
    monthly: 31,
    annual: 365,
    trial: 7,
    custom: 30,
    lifetime: 0,
  };

  function getCookie(name) {
    const prefix = `${name}=`;
    const parts = document.cookie ? document.cookie.split(";") : [];
    for (const part of parts) {
      const trimmed = part.trim();
      if (trimmed.startsWith(prefix)) {
        return decodeURIComponent(trimmed.slice(prefix.length));
      }
    }
    return "";
  }

  function showToast(message, level = "info") {
    const toast = document.getElementById("admin-toast");
    const announcer = document.getElementById("admin-live-announcer");
    toast.className = "toast";
    if (level === "danger") toast.classList.add("alert-danger");
    else if (level === "warning") toast.classList.add("alert-warning");
    else if (level === "success") toast.classList.add("alert-success");
    toast.textContent = message;
    toast.hidden = false;
    announcer.textContent = message;
  }

  async function apiFetch(url, options = {}) {
    const method = (options.method || "GET").toUpperCase();
    const headers = Object.assign({}, options.headers || {});
    if (options.body !== undefined && !headers["Content-Type"]) {
      headers["Content-Type"] = "application/json";
    }
    if (!["GET", "HEAD", "OPTIONS"].includes(method)) {
      const csrf = getCookie("lky_csrf");
      if (csrf) headers["X-CSRF-Token"] = csrf;
    }
    const resp = await fetch(url, {
      ...options,
      method,
      headers,
      credentials: "same-origin",
    });
    const text = await resp.text();
    let data = {};
    if (text) {
      try {
        data = JSON.parse(text);
      } catch {
        data = { message: "服务端返回了非 JSON 响应" };
      }
    }
    if (!resp.ok) {
      const err = new Error(data.message || `请求失败（HTTP ${resp.status}）`);
      err.status = resp.status;
      err.code = data.code || "";
      throw err;
    }
    return data;
  }

  function bindPasswordToggles() {
    document.querySelectorAll(".toggle-pw-btn").forEach((btn) => {
      btn.addEventListener("click", () => {
        const input = document.getElementById(btn.dataset.target || "");
        if (!input) return;
        const show = input.type === "password";
        input.type = show ? "text" : "password";
        btn.setAttribute("aria-pressed", show ? "true" : "false");
        btn.setAttribute("aria-label", show ? "隐藏令牌" : "显示令牌");
        btn.classList.toggle("is-visible", show);
      });
    });
  }

  const HASH_TO_TAB = {
    "#invites": "tab-adm-invites",
    "#accounts": "tab-adm-accounts",
    "#system": "tab-adm-system",
    "#ota": "tab-adm-system",
    "#gric": "tab-adm-system",
  };
  const TAB_TO_HASH = {
    "tab-adm-invites": "#invites",
    "tab-adm-accounts": "#accounts",
    "tab-adm-system": "#system",
  };

  function activateAdminTab(tabId, { syncHash = true } = {}) {
    const tabs = Array.from(document.querySelectorAll(".workspace-tab"));
    for (const tab of tabs) {
      const selected = tab.id === tabId;
      tab.setAttribute("aria-selected", selected ? "true" : "false");
      const panel = document.getElementById(tab.getAttribute("aria-controls") || "");
      if (panel) panel.hidden = !selected;
    }
    if (syncHash && TAB_TO_HASH[tabId] && window.location.hash !== TAB_TO_HASH[tabId]) {
      try {
        window.history.replaceState(null, "", TAB_TO_HASH[tabId]);
      } catch {
        // Ignore history restrictions
      }
    }
  }

  function syncTabFromHash() {
    const h = (window.location.hash || "").trim().toLowerCase();
    const targetTab = HASH_TO_TAB[h];
    if (targetTab) {
      activateAdminTab(targetTab, { syncHash: false });
      if (h === "#ota") {
        const card = document.getElementById("ota-update-card");
        if (card) card.scrollIntoView({ behavior: "smooth", block: "start" });
      } else if (h === "#gric") {
        const sec = document.getElementById("gric-extract-section");
        if (sec) sec.scrollIntoView({ behavior: "smooth", block: "start" });
      }
    }
  }

  function openConfirm(title, desc, onConfirm, { confirmLabel = "确认执行", danger = true } = {}) {
    pendingConfirmAction = onConfirm;
    document.getElementById("admin-confirm-title").textContent = title;
    document.getElementById("admin-confirm-desc").textContent = desc;
    const btn = document.getElementById("btn-adm-confirm");
    btn.textContent = confirmLabel;
    btn.className = danger ? "btn-danger" : "btn-primary";
    const dialog = document.getElementById("admin-confirm-dialog");
    if (!dialog.open) dialog.showModal();
  }

  function renderOverview(ov) {
    document.getElementById("admin-login-section").hidden = true;
    document.getElementById("admin-dashboard-section").hidden = false;
    document.getElementById("btn-admin-logout").hidden = false;

    document.getElementById("ov-date").textContent = ov.today_cst || "--";
    const quota = ov.quota || {};
    document.getElementById("ov-quota").textContent = `${quota.accounts_count ?? 0} / ${quota.max_accounts ?? 0}`;

    const stats = ov.stats || {};
    document.getElementById("ov-today-ok").textContent = `${stats.today_success ?? 0} 成功`;
    document.getElementById("ov-today-fail").textContent = `部分失败 ${stats.today_partial_failed ?? 0} · 失败 ${stats.today_failed ?? 0}`;
    document.getElementById("ov-auth-invalid").textContent = String(stats.auth_invalid ?? 0);

    const sched = ov.scheduler || {};
    document.getElementById("ov-scheduler").textContent = `调度器：${
      sched.paused ? "已暂停/熔断" : sched.running ? "运行中" : "待命"
    }`;

    document.getElementById("ov-invites-summary").textContent = `${stats.active_invites ?? 0} / ${stats.total_invites ?? stats.active_invites ?? 0}`;

    const circuitBanner = document.getElementById("circuit-banner");
    circuitBanner.hidden = !sched.paused;
    document.getElementById("circuit-reason-text").textContent =
      sched.pause_reason || "管理员已手动暂停后台任务调度。";

    const sec = ov.secrets || {};
    document.getElementById("ov-secrets").textContent = `签名密钥：${sec.configured ? "已就绪" : "未配置"}`;
    const gricLabel = sec.has_gric_secret
      ? `已配置（${sec.gric_source === "db" ? "后台" : "环境变量"}）`
      : "未配置";
    document.getElementById("secrets-meta-line").textContent = sec.configured
      ? `来源：${sec.source || "--"} · APK 版本：${sec.apk_version || "未知"} · nativeAppCode：${sec.has_native_app_code ? "有" : "无"} · loginAppCode：${sec.has_login_app_code ? "有" : "无"} · GRIC 车联密钥：${gricLabel} · 更新：${sec.updated_at || "--"}`
      : `当前尚未配置应用签名密钥，请点击上方按钮从官方 CDN 提取或手动导入（GRIC 车联密钥：${gricLabel}）。`;
    const clearGricBtn = document.getElementById("btn-clear-gric-secret");
    if (clearGricBtn) clearGricBtn.hidden = !sec.gric_secret_in_db;
    const clearAppSecBtn = document.getElementById("btn-clear-lynkco-appsecret");
    if (clearAppSecBtn) clearAppSecBtn.hidden = !sec.lynkco_appsecret_in_db;

    // Ed25519 公钥元信息
    const pub = ov.invite_crypto || {};
    latestPublicKeyPem = pub.public_key_pem || "";
    document.getElementById("pubkey-meta-line").textContent =
      `算法：${pub.algorithm || "Ed25519"} · Key ID：${pub.key_id || "--"} · 公钥前 16B：${(pub.public_key_hex || "").slice(0, 32)}…`;

    // 站点设置表单
    const settings = ov.settings || {};
    document.getElementById("adm-max-accounts").value = String(settings.max_accounts ?? 20);
    document.getElementById("adm-announcement").value = settings.announcement || "";
    document.getElementById("adm-scheduler-paused").checked = Boolean(sched.paused);

    const reqInviteBox = document.getElementById("adm-require-invite");
    reqInviteBox.checked = Boolean(settings.require_invite_code);
    const isPublic = settings.run_mode === "public";
    reqInviteBox.disabled = false;
    document.getElementById("adm-invite-lock-label").textContent = isPublic
      ? "注册要求邀请码（公网模式默认开启，可动态开关）"
      : "注册要求邀请码";

    renderAdminRemoteControlState(Boolean(settings.remote_control_enabled));
    currentRunMode = settings.run_mode || "self_hosted";
    renderAdminInviteToggleState(Boolean(settings.require_invite_code), currentRunMode);
    renderSetupWizard(ov);

    renderAdminAlertStatus(ov.admin_alert || {});
    if (ov.gric_extract) {
      if (ov.gric_extract.session && ov.gric_extract.session.mode === "device_flow") {
        activateGricModeTab("tab-gric-device");
        renderGricDeviceState(ov.gric_extract);
      } else {
        renderGricExtractState(ov.gric_extract);
      }
    }
    if (ov.ota) {
      renderOtaState(ov.ota);
    }
  }

  function renderAdminInviteToggleState(enabled, runMode) {
    currentRequireInviteCode = Boolean(enabled);
    const pill = document.getElementById("adm-invite-ov-pill");
    const btn = document.getElementById("btn-adm-invite-ov-toggle");
    const hint = document.getElementById("adm-invite-ov-hint");
    const bar = document.getElementById("adm-invite-ov-bar");
    if (!pill || !btn) return;
    if (currentRequireInviteCode) {
      pill.textContent = runMode === "public" ? "已开启（公网推荐）" : "已开启";
      pill.className = "pill pill-success";
      btn.textContent = "关闭邀请码门槛";
      btn.className = "btn-sm";
    } else {
      pill.textContent = "已关闭（开放注册）";
      pill.className = runMode === "public" ? "pill pill-warning" : "pill";
      btn.textContent = "开启邀请码门槛";
      btn.className = "btn-sm btn-primary";
    }
    if (hint) {
      hint.textContent = runMode === "public"
        ? "公网模式可动态开关；关闭后任何人都可自助注册，但仍受「最大托管账号上限」保护。"
        : "自部署模式可按需开启或关闭邀请码门槛；无论是否开启，均受最大托管名额上限保护。";
    }
    if (bar) bar.classList.toggle("is-enabled", currentRequireInviteCode);
  }

  function bindAdminInviteToggle() {
    const btn = document.getElementById("btn-adm-invite-ov-toggle");
    if (!btn) return;
    const doPatch = async (targetEnabled) => {
      try {
        const res = await apiFetch("/api/admin/settings", {
          method: "PATCH",
          body: JSON.stringify({ require_invite_code: Boolean(targetEnabled) }),
        });
        const s = res.settings || {};
        renderAdminInviteToggleState(Boolean(s.require_invite_code), s.run_mode || currentRunMode);
        const box = document.getElementById("adm-require-invite");
        if (box) box.checked = Boolean(s.require_invite_code);
        showToast(
          s.require_invite_code ? "已开启新用户注册邀请码门槛" : "已关闭邀请码门槛（仍受名额上限保护）",
          s.require_invite_code ? "success" : "warning"
        );
      } catch (err) {
        showToast(err.message, "danger");
      }
    };
    btn.addEventListener("click", () => {
      const next = !currentRequireInviteCode;
      if (!next && currentRunMode === "public") {
        openConfirm(
          "公网模式关闭注册邀请码？",
          "当前处于公网（public）模式。关闭后任何访问者都可无需邀请码直接注册账号（仍受最大托管名额上限约束）。确定关闭吗？",
          () => doPatch(false),
          { confirmLabel: "确认关闭邀请码", danger: true }
        );
      } else {
        doPatch(next);
      }
    });
  }

  function renderSetupWizard(ov) {
    const wizard = document.getElementById("adm-setup-wizard");
    if (!wizard) return;
    const sec = (ov && ov.secrets) || {};
    const step1Done = Boolean(sec.configured);
    const step2Skipped = (() => {
      try {
        return localStorage.getItem(WIZARD_SKIP_STEP2_KEY) === "1";
      } catch {
        return false;
      }
    })();
    const step2Done = Boolean(sec.has_gric_secret) || step2Skipped;
    const step3Done = Boolean((ov && ov.quota && ov.quota.accounts_count) > 0);
    const doneCount = (step1Done ? 1 : 0) + (step2Done ? 1 : 0) + (step3Done ? 1 : 0);

    const prog = document.getElementById("wizard-progress-pill");
    if (prog) {
      prog.textContent = `已完成 ${doneCount} / 3`;
      prog.className = doneCount === 3 ? "pill pill-success tnum" : "pill tnum";
    }
    const s1 = document.getElementById("wizard-step1-pill");
    if (s1) {
      s1.textContent = step1Done ? "已就绪" : "待配置";
      s1.className = step1Done ? "pill pill-success" : "pill pill-warning";
    }
    const s1Desc = document.getElementById("wizard-step1-desc");
    if (s1Desc) {
      s1Desc.textContent = step1Done
        ? `应用签名密钥已静默就绪（来源：${sec.source || "自动"}）。`
        : "尚未检测到应用签名密钥，请前往系统设置一键从官方 CDN 提取。";
    }
    const s2 = document.getElementById("wizard-step2-pill");
    if (s2) {
      s2.textContent = sec.has_gric_secret ? "已就绪" : step2Skipped ? "已跳过" : "可跳过";
      s2.className = sec.has_gric_secret ? "pill pill-success" : "pill";
    }
    const s2Desc = document.getElementById("wizard-step2-desc");
    if (s2Desc) {
      s2Desc.textContent = sec.has_gric_secret
        ? "GRIC 车联密钥已加密入库，实时车况与远程车控已解锁。"
        : step2Skipped
        ? "您已暂跳过此步，后续可随时在 GRIC 面板通过 Device Flow 授权提取。"
        : "仅在需要实时车况/远程车控时配置，支持免 PAT GitHub 一键授权。";
    }

    const userCollapsed = (() => {
      try {
        return localStorage.getItem(WIZARD_COLLAPSED_KEY);
      } catch {
        return null;
      }
    })();
    if (userCollapsed === "1") {
      wizard.open = false;
    } else if (!step1Done || (userCollapsed === "0")) {
      wizard.open = true;
    }
  }

  function bindSetupWizard() {
    const wizard = document.getElementById("adm-setup-wizard");
    if (wizard) {
      wizard.addEventListener("toggle", () => {
        try {
          localStorage.setItem(WIZARD_COLLAPSED_KEY, wizard.open ? "0" : "1");
        } catch {
          // ignore
        }
      });
    }
    const btnS1 = document.getElementById("btn-wizard-goto-secrets");
    if (btnS1) {
      btnS1.addEventListener("click", () => {
        activateAdminTab("tab-adm-system");
        const el = document.getElementById("secrets-meta-line");
        if (el) el.scrollIntoView({ behavior: "smooth", block: "center" });
      });
    }
    const btnS2 = document.getElementById("btn-wizard-goto-gric");
    if (btnS2) {
      btnS2.addEventListener("click", () => {
        activateAdminTab("tab-adm-system", { syncHash: false });
        activateGricModeTab("tab-gric-device");
        const sec = document.getElementById("gric-extract-section");
        if (sec) sec.scrollIntoView({ behavior: "smooth", block: "start" });
      });
    }
    const btnSkip2 = document.getElementById("btn-wizard-skip-gric");
    if (btnSkip2) {
      btnSkip2.addEventListener("click", () => {
        try {
          localStorage.setItem(WIZARD_SKIP_STEP2_KEY, "1");
        } catch {
          // ignore
        }
        refreshAll();
        showToast("已跳过 GRIC 密钥步骤（后续可随时开启）", "info");
      });
    }
  }

  function renderAdminRemoteControlState(enabled) {
    currentRemoteControlEnabled = Boolean(enabled);
    const pillText = currentRemoteControlEnabled ? "已开启" : "已关闭（默认安全状态）";
    const pillCls = currentRemoteControlEnabled ? "pill pill-warning" : "pill";
    const btnText = currentRemoteControlEnabled ? "一键关闭全站车控" : "一键开启全站车控";
    const btnCls = currentRemoteControlEnabled ? "btn-sm btn-danger" : "btn-sm btn-primary";

    const ovPill = document.getElementById("adm-rc-ov-pill");
    const ovBtn = document.getElementById("btn-adm-rc-ov-toggle");
    const ovBar = ovBtn ? ovBtn.closest(".admin-rc-overview-bar") : null;
    if (ovPill) {
      ovPill.textContent = pillText;
      ovPill.className = pillCls;
    }
    if (ovBtn) {
      ovBtn.textContent = btnText;
      ovBtn.className = btnCls;
    }
    if (ovBar) ovBar.classList.toggle("is-enabled", currentRemoteControlEnabled);

    const cardPill = document.getElementById("adm-rc-pill");
    const cardBtn = document.getElementById("btn-adm-rc-toggle");
    const cardEl = document.getElementById("adm-rc-control-card");
    if (cardPill) {
      cardPill.textContent = pillText;
      cardPill.className = pillCls;
    }
    if (cardBtn) {
      cardBtn.textContent = btnText;
      cardBtn.className = btnCls;
    }
    if (cardEl) cardEl.classList.toggle("is-enabled", currentRemoteControlEnabled);

    const rcCheckbox = document.getElementById("adm-remote-control-enabled");
    if (rcCheckbox) rcCheckbox.checked = currentRemoteControlEnabled;
  }

  function bindAdminRemoteControlToggle() {
    const doToggle = async (targetEnabled) => {
      try {
        const res = await apiFetch("/api/admin/remote-control", {
          method: "PUT",
          body: JSON.stringify({ enabled: Boolean(targetEnabled) }),
        });
        renderAdminRemoteControlState(Boolean(res.remote_control_enabled));
        showToast(
          res.remote_control_enabled
            ? "已开启全站远程车控（用户仍须完成 50 秒风险免责确认）"
            : "已关闭全站远程车控，所有车控请求已即时阻断",
          res.remote_control_enabled ? "warning" : "success"
        );
      } catch (err) {
        showToast(err.message, "danger");
      }
    };

    const handleClick = () => {
      const next = !currentRemoteControlEnabled;
      if (next) {
        openConfirm(
          "开启全站远程车控总开关",
          "开启后，托管车主将看到远程车控入口。每位用户仍须亲自完整阅读 50 秒风险免责条款并开启个人开关后才能发送指令；管理后台始终不可查看任何车辆、GPS、轨迹或控车记录。确定开启吗？",
          () => doToggle(true),
          { confirmLabel: "确认开启全站车控", danger: false }
        );
      } else {
        doToggle(false);
      }
    };

    const ovBtn = document.getElementById("btn-adm-rc-ov-toggle");
    const cardBtn = document.getElementById("btn-adm-rc-toggle");
    if (ovBtn) ovBtn.addEventListener("click", handleClick);
    if (cardBtn) cardBtn.addEventListener("click", handleClick);
  }

  function stopGricPolling() {
    if (gricPollTimer) {
      clearInterval(gricPollTimer);
      gricPollTimer = null;
    }
  }

  function startGricPolling() {
    if (gricPollTimer) return;
    gricPollTimer = setInterval(async () => {
      try {
        const res = await apiFetch("/api/admin/secrets/gric-extract/status?poll=1");
        renderGricExtractState(res);
        const st = res && res.session && res.session.state;
        if (st === "completed") {
          stopGricPolling();
          showToast("GRIC 密钥已端到端解密并加密入库，第二层实时车况已解锁！", "success");
          await refreshAll();
        } else if (st === "failed" || st === "expired") {
          stopGricPolling();
          showToast((res.session && res.session.message) || "GRIC 云端提取未成功", "warning");
        }
      } catch {
        // Ignore transient poll errors
      }
    }, 5000);
  }

  function renderGricExtractState(data) {
    const patPill = document.getElementById("gric-extract-pat-pill");
    const statusLine = document.getElementById("gric-extract-status-line");
    const progEl = document.getElementById("gric-extract-progress");
    const cancelBtn = document.getElementById("btn-gric-extract-cancel");
    const manualPanel = document.getElementById("gric-manual-panel");
    const pubOut = document.getElementById("gric-pub-key-out");
    const nonceOut = document.getElementById("gric-nonce-out");
    const wfLink = document.getElementById("gric-workflow-link");
    const runLink = document.getElementById("gric-run-link");
    const repoInput = document.getElementById("gric-gh-repo");
    const refInput = document.getElementById("gric-gh-ref");
    const clearPatBtn = document.getElementById("btn-clear-gric-pat");
    if (!patPill || !statusLine) return;

    const cfg = (data && data.config) || {};
    const sess = (data && data.session) || null;
    if (cfg.has_github_pat) {
      patPill.textContent = `一键云端就绪（${cfg.pat_source === "db" ? "后台PAT" : "环境变量"}）`;
      patPill.className = "pill pill-success";
    } else {
      patPill.textContent = "免 Token 模式可用";
      patPill.className = "pill";
    }
    if (repoInput && !repoInput.value && cfg.github_repo) repoInput.value = cfg.github_repo;
    if (refInput && !refInput.value && cfg.github_ref) refInput.value = cfg.github_ref;
    if (clearPatBtn) clearPatBtn.hidden = !cfg.pat_in_db;
    if (wfLink && cfg.workflow_url) wfLink.href = cfg.workflow_url;

    const st = (sess && sess.state) || "idle";
    const active = st === "awaiting_paste" || st === "queued" || st === "in_progress";
    if (cancelBtn) cancelBtn.hidden = !active;
    if (progEl) progEl.hidden = !(st === "queued" || st === "in_progress");
    if (runLink) {
      if (sess && sess.run_url) {
        runLink.href = sess.run_url;
        runLink.hidden = false;
      } else {
        runLink.hidden = true;
      }
    }
    if (manualPanel) {
      const showManual = Boolean(sess && sess.mode === "manual" && st === "awaiting_paste");
      manualPanel.hidden = !showManual;
      if (showManual) {
        if (pubOut) pubOut.value = sess.sealed_pub_key || "";
        if (nonceOut) nonceOut.value = sess.job_nonce || "";
      }
    }

    if (sess && sess.message) {
      statusLine.textContent = sess.message;
    } else {
      statusLine.textContent = "服务端仅在内存生成一次性 X25519 公私钥，GitHub Actions 无头模拟器提取验证后仅返回 CCSEAL1 密文，全程零明文泄露、零硬编码。";
    }

    if (sess && sess.mode === "auto" && (st === "queued" || st === "in_progress")) {
      startGricPolling();
    } else {
      stopGricPolling();
    }
  }

  function activateGricModeTab(tabId) {
    const ids = ["tab-gric-device", "tab-gric-classic"];
    for (const id of ids) {
      const tab = document.getElementById(id);
      if (!tab) continue;
      const sel = id === tabId;
      tab.setAttribute("aria-selected", sel ? "true" : "false");
      const panel = document.getElementById(tab.getAttribute("aria-controls") || "");
      if (panel) panel.hidden = !sel;
    }
  }

  function stopGricDevicePolling() {
    if (gricDevicePollTimer) {
      clearInterval(gricDevicePollTimer);
      gricDevicePollTimer = null;
    }
  }

  function startGricDevicePolling(intervalSec = 5) {
    if (gricDevicePollTimer) return;
    const ms = Math.max(4000, Math.min(30000, Number(intervalSec || 5) * 1000));
    gricDevicePollTimer = setInterval(async () => {
      try {
        const res = await apiFetch("/api/admin/gric-extract/device/status?poll=1");
        renderGricDeviceState(res);
        const st = res && res.session && res.session.state;
        if (st === "completed") {
          stopGricDevicePolling();
          showToast("GitHub Device Flow 提取成功，GRIC 密钥已加密入库！", "success");
          await refreshAll();
        } else if (st === "failed" || st === "expired") {
          stopGricDevicePolling();
          showToast((res.session && res.session.message) || "GitHub 授权提取未成功", "warning");
        }
      } catch {
        // ignore transient poll errors
      }
    }, ms);
  }

  function renderGricDeviceState(data) {
    const statusLine = document.getElementById("gric-device-status-line");
    const codeBox = document.getElementById("gric-device-code-box");
    const userCodeEl = document.getElementById("gric-device-user-code");
    const verifyLink = document.getElementById("gric-device-verify-link");
    const metaEl = document.getElementById("gric-device-meta");
    const runLink = document.getElementById("gric-device-run-link");
    const cancelBtn = document.getElementById("btn-gric-device-cancel");
    const fallbackBox = document.getElementById("gric-device-fallback-box");
    const fallbackText = document.getElementById("gric-device-fallback-text");
    const progEl = document.getElementById("gric-extract-progress");
    const optsDetails = document.getElementById("gric-device-opts-details");

    if (!statusLine) return;
    const sess = (data && data.session) || null;
    if (data && data.ok === false && data.code === "missing_client_id") {
      if (fallbackBox && fallbackText) {
        fallbackText.textContent = data.message || "尚未配置 GitHub OAuth Client ID，请填写后重试或切换至免 Token 手动模式。";
        fallbackBox.hidden = false;
      }
      if (optsDetails) optsDetails.open = true;
      if (codeBox) codeBox.hidden = true;
      if (cancelBtn) cancelBtn.hidden = true;
      stopGricDevicePolling();
      return;
    }
    if (fallbackBox) fallbackBox.hidden = true;

    const st = (sess && sess.state) || "idle";
    const active = ["awaiting_device_auth", "preparing_fork", "queued", "in_progress"].includes(st);
    if (cancelBtn) cancelBtn.hidden = !active;
    if (progEl) progEl.hidden = !["preparing_fork", "queued", "in_progress"].includes(st);

    if (st === "awaiting_device_auth" && sess) {
      if (codeBox) codeBox.hidden = false;
      if (userCodeEl) userCodeEl.textContent = sess.user_code || "----";
      const uri = String(sess.verification_uri || "https://github.com/login/device");
      if (verifyLink && /^https:\/\/github\.com\//i.test(uri)) {
        verifyLink.href = uri;
      }
      if (metaEl) {
        metaEl.textContent = `授权码剩余有效期约 ${sess.device_expires_in_sec || 900} 秒 · 轮询间隔 ${sess.poll_interval_sec || 5} 秒（确认后将自动 Fork 并派发提取工作流）`;
      }
    } else if (codeBox) {
      codeBox.hidden = true;
    }

    if (runLink) {
      if (sess && sess.run_url && /^https:\/\/github\.com\//i.test(String(sess.run_url))) {
        runLink.href = sess.run_url;
        runLink.hidden = false;
      } else {
        runLink.hidden = true;
      }
    }

    if (sess && sess.message) {
      statusLine.textContent = sess.message;
    } else {
      statusLine.textContent = "临时授权令牌仅存于服务端内存，提取完毕或取消后立即清零，不落盘、不写入数据库。";
    }

    if (active) {
      startGricDevicePolling(sess.poll_interval_sec || 5);
    } else {
      stopGricDevicePolling();
    }
  }

  function bindGricDeviceControls() {
    for (const id of ["tab-gric-device", "tab-gric-classic"]) {
      const tab = document.getElementById(id);
      if (tab) tab.addEventListener("click", () => activateGricModeTab(id));
    }

    const fallbackBtn = document.getElementById("btn-gric-fallback-manual");
    if (fallbackBtn) {
      fallbackBtn.addEventListener("click", () => activateGricModeTab("tab-gric-classic"));
    }

    const startBtn = document.getElementById("btn-gric-device-start");
    if (startBtn) {
      startBtn.addEventListener("click", async () => {
        const clientId = (document.getElementById("gric-device-client-id")?.value || "").trim();
        const sysimgApi = document.getElementById("gric-device-sysimg-api")?.value || "31";
        startBtn.disabled = true;
        try {
          const res = await apiFetch("/api/admin/gric-extract/device/start", {
            method: "POST",
            body: JSON.stringify({ client_id: clientId, sysimg_api: sysimgApi }),
          });
          renderGricDeviceState(res);
          if (res.ok) {
            showToast("已生成 GitHub 设备授权码，请复制后前往 GitHub 确认", "success");
          } else {
            showToast(res.message || "尚未配置 GitHub OAuth Client ID", "warning");
          }
        } catch (err) {
          showToast(err.message || "发起 GitHub 授权失败", "danger");
        } finally {
          startBtn.disabled = false;
        }
      });
    }

    const cancelBtn = document.getElementById("btn-gric-device-cancel");
    if (cancelBtn) {
      cancelBtn.addEventListener("click", async () => {
        try {
          const res = await apiFetch("/api/admin/gric-extract/device/cancel", { method: "POST" });
          renderGricDeviceState(res);
          showToast("已取消 GitHub 授权并清空临时令牌", "info");
        } catch (err) {
          showToast(err.message || "取消失败", "danger");
        }
      });
    }

    const copyCodeBtn = document.getElementById("btn-copy-gric-device-code");
    if (copyCodeBtn) {
      copyCodeBtn.addEventListener("click", async () => {
        const code = (document.getElementById("gric-device-user-code")?.textContent || "").trim();
        if (!code || code === "----") return;
        try {
          await navigator.clipboard.writeText(code);
          showToast(`已复制授权码 ${code}`, "success");
        } catch {
          showToast("复制失败，请手动复制", "warning");
        }
      });
    }
  }

  function formatBytes(bytes) {
    const n = Number(bytes || 0);
    if (!n || n <= 0) return "--";
    if (n >= 1024 * 1024) return `${(n / (1024 * 1024)).toFixed(2)} MB`;
    if (n >= 1024) return `${(n / 1024).toFixed(1)} KB`;
    return `${n} B`;
  }

  function stopOtaPolling() {
    if (otaPollTimer) {
      clearInterval(otaPollTimer);
      otaPollTimer = null;
    }
  }

  function startOtaRestartReconnect(expectedVersion) {
    stopOtaPolling();
    if (otaRestartTimer) return;
    let attempts = 0;
    otaRestartTimer = setInterval(async () => {
      attempts += 1;
      try {
        const resp = await fetch("/api/health", { cache: "no-store" });
        if (resp.ok) {
          const data = await resp.json();
          if (data && data.ok) {
            if (!expectedVersion || data.version === expectedVersion) {
              clearInterval(otaRestartTimer);
              otaRestartTimer = null;
              showToast(`服务已恢复（当前 v${data.version || ""}），正在刷新页面…`, "success");
              setTimeout(() => window.location.reload(), 900);
            } else if (attempts >= 12) {
              clearInterval(otaRestartTimer);
              otaRestartTimer = null;
              showToast(
                `服务已恢复但仍运行在 v${data.version || "--"}（可能已自动回滚），正在刷新页面查看状态`,
                "warning"
              );
              setTimeout(() => window.location.reload(), 1200);
            }
          }
        }
      } catch {
        // 服务正在重启中，静默等待下次轮询
      }
      if (attempts >= 40) {
        clearInterval(otaRestartTimer);
        otaRestartTimer = null;
        showToast("等待服务自动重启超时，请手动刷新或检查宿主机进程状态", "warning");
      }
    }, 1500);
  }

  function startOtaPolling() {
    if (otaPollTimer) return;
    otaPollTimer = setInterval(async () => {
      try {
        const st = await apiFetch("/api/admin/ota/status");
        renderOtaState(st);
      } catch (err) {
        if (err && err.status === 401) stopOtaPolling();
      }
    }, 500);
  }

  function renderOtaState(st) {
    if (!st) return;
    currentOtaState = st;
    const modeLabels = {
      windows_exe: "Windows 桌面版",
      docker: "Docker 只读容器",
      linux_systemd: "Linux 服务端",
      source: "源码部署模式",
    };
    const metaLine = document.getElementById("ota-meta-line");
    const modePill = document.getElementById("ota-mode-pill");
    const statusPill = document.getElementById("ota-status-pill");
    const banner = document.getElementById("ota-update-banner");
    const bannerVer = document.getElementById("ota-banner-version");
    const bannerNotes = document.getElementById("ota-banner-notes");
    const latestBox = document.getElementById("ota-latest-box");
    const latestTitle = document.getElementById("ota-latest-title");
    const latestMeta = document.getElementById("ota-latest-meta");
    const notesPre = document.getElementById("ota-notes-pre");
    const shaLine = document.getElementById("ota-sha-line");
    const guidanceLine = document.getElementById("ota-guidance-line");
    const cmdBox = document.getElementById("ota-cmd-box");
    const cmdPre = document.getElementById("ota-cmd-pre");
    const progressWrap = document.getElementById("ota-progress-wrap");
    const progressText = document.getElementById("ota-progress-text");
    const progressPct = document.getElementById("ota-progress-pct");
    const progressBar = document.getElementById("ota-progress-bar");
    const applyBtn = document.getElementById("btn-ota-apply");
    const predownloadBtn = document.getElementById("btn-ota-predownload");
    const cancelBtn = document.getElementById("btn-ota-cancel");
    const autoCheckEl = document.getElementById("ota-auto-check");
    const notifyAdminEl = document.getElementById("ota-notify-admin");
    const releasesLink = document.getElementById("ota-releases-link");

    if (!metaLine || !modePill || !statusPill) return;

    const manifest = st.manifest || null;
    const latestVer = st.latest_version || (manifest && manifest.version) || "";
    const notes = st.release_notes || (manifest && manifest.releaseNotes) || "";
    const pubAt = st.published_at || (manifest && manifest.publishedAtIso) || "";
    const sha = st.sha256 || (manifest && manifest.sha256) || "";
    const bytes = st.bytes || (manifest && manifest.bytes) || 0;
    const srcMirror = st.source_mirror || "";
    const hasUpdate = Boolean(st.update_available && latestVer);
    const task = st.task || {};
    const phase = task.phase || "idle";
    const busy = Boolean(st.busy || ["downloading", "verified", "applying", "cancelling"].includes(phase));

    if (st.runtime_mode === "docker" && st.can_self_apply) {
      modePill.textContent = st.docker_overlay_active
        ? "Docker 容器 · 热更新运行中"
        : "Docker 容器 · 支持一键更新";
    } else {
      modePill.textContent = modeLabels[st.runtime_mode] || st.runtime_mode || "--";
    }
    metaLine.textContent = `当前版本：v${st.current_version || "--"} · 上次检查：${st.last_check_at ? st.last_check_at.replace("T", " ").slice(0, 19) : "尚未检查"}${srcMirror ? `（${srcMirror}）` : ""}`;

    if (st.releases_page_url && releasesLink) releasesLink.href = st.releases_page_url;
    if (st.settings) {
      if (autoCheckEl) autoCheckEl.checked = Boolean(st.settings.auto_check_enabled);
      if (notifyAdminEl) notifyAdminEl.checked = Boolean(st.settings.notify_admin_on_update);
    }

    if (phase === "restarting") {
      statusPill.textContent = "正在重启升级";
      statusPill.className = "pill pill-warning";
    } else if (busy) {
      statusPill.textContent = phase === "applying" ? "正在应用" : "下载中";
      statusPill.className = "pill pill-warning";
    } else if (phase === "failed" || st.last_error) {
      statusPill.textContent = "异常";
      statusPill.className = "pill pill-danger";
    } else if (hasUpdate) {
      statusPill.textContent = `发现新版 v${latestVer}`;
      statusPill.className = "pill pill-success";
    } else if (st.last_check_at) {
      statusPill.textContent = "已是最新";
      statusPill.className = "pill";
    } else {
      statusPill.textContent = "待检查";
      statusPill.className = "pill";
    }

    if (banner) {
      banner.hidden = !hasUpdate;
      if (hasUpdate) {
        bannerVer.textContent = `v${latestVer}`;
        bannerNotes.textContent = notes ? notes.split("\n")[0].slice(0, 140) : "点击右侧按钮查看完整更新说明与升级方式。";
      }
    }

    if (latestBox) {
      latestBox.hidden = !latestVer;
      if (latestVer) {
        latestTitle.textContent = hasUpdate ? `最新可用版本：v${latestVer}` : `远程清单版本：v${latestVer}（当前已是最新）`;
        latestMeta.textContent = `${pubAt ? pubAt.slice(0, 10) : "--"} · ${formatBytes(bytes)}`;
        notesPre.textContent = notes || "无更新说明";
        shaLine.textContent = sha ? `SHA-256: ${sha}` : "";
      }
    }

    if (guidanceLine) {
      guidanceLine.textContent = st.last_error ? `最近检查失败：${st.last_error}` : st.apply_guidance || "";
    }

    if (cmdBox && cmdPre) {
      const showCmd = Boolean(!st.can_self_apply && st.cli_upgrade_command);
      cmdBox.hidden = !showCmd;
      if (showCmd) cmdPre.textContent = st.cli_upgrade_command;
    }

    if (applyBtn) {
      applyBtn.hidden = !(hasUpdate && st.can_self_apply);
      applyBtn.disabled = busy;
    }
    if (predownloadBtn) {
      predownloadBtn.hidden = !(hasUpdate && !st.can_self_apply && st.can_predownload);
      predownloadBtn.disabled = busy;
    }
    if (cancelBtn) {
      cancelBtn.hidden = !(phase === "downloading" || phase === "cancelling");
    }

    if (progressWrap && progressText && progressPct && progressBar) {
      const showProgress = phase !== "idle";
      progressWrap.hidden = !showProgress;
      if (showProgress) {
        const pct = Math.max(0, Math.min(100, Number(task.progress_percent || 0)));
        progressBar.value = pct;
        progressPct.textContent = `${pct}%`;
        progressText.textContent = task.message || (task.error ? `失败：${task.error}` : phase);
      }
    }

    if (busy) {
      startOtaPolling();
    } else if (phase === "restarting") {
      startOtaRestartReconnect(task.target_version || latestVer);
    } else {
      stopOtaPolling();
    }
  }

  function bindOtaControls() {
    const gotoBtn = document.getElementById("btn-goto-ota");
    const checkBtn = document.getElementById("btn-ota-check");
    const applyBtn = document.getElementById("btn-ota-apply");
    const predownloadBtn = document.getElementById("btn-ota-predownload");
    const cancelBtn = document.getElementById("btn-ota-cancel");
    const copyCmdBtn = document.getElementById("btn-copy-ota-cmd");
    const autoCheckEl = document.getElementById("ota-auto-check");
    const notifyAdminEl = document.getElementById("ota-notify-admin");

    if (gotoBtn) {
      gotoBtn.addEventListener("click", () => {
        activateAdminTab("tab-adm-system", { syncHash: false });
        try {
          window.history.replaceState(null, "", "#ota");
        } catch {
          // ignore
        }
        const card = document.getElementById("ota-update-card");
        if (card) card.scrollIntoView({ behavior: "smooth", block: "start" });
      });
    }

    if (checkBtn) {
      checkBtn.addEventListener("click", async () => {
        const orig = checkBtn.textContent;
        checkBtn.disabled = true;
        checkBtn.textContent = "检查中…";
        try {
          const st = await apiFetch("/api/admin/ota/check", {
            method: "POST",
            body: JSON.stringify({ channel: "auto" }),
          });
          renderOtaState(st);
          if (st.update_available) {
            showToast(`发现新版本 v${st.latest_version}（来源：${st.source_mirror || "多镜像"}）`, "success");
          } else {
            showToast(`当前已是最新版本（v${st.current_version}）`, "success");
          }
        } catch (err) {
          showToast(err.message, "danger");
          try {
            const st = await apiFetch("/api/admin/ota/status");
            renderOtaState(st);
          } catch {
            // ignore
          }
        } finally {
          checkBtn.disabled = false;
          checkBtn.textContent = orig;
        }
      });
    }

    if (applyBtn) {
      applyBtn.addEventListener("click", () => {
        const targetVer = (currentOtaState && currentOtaState.latest_version) || "";
        openConfirm(
          `确认在线升级至 v${targetVer}`,
          "升级前将自动校验 SHA-256 并备份旧版（服务端同步执行 SQLite 在线热备份），完成后会自动短暂重启服务（约 3–10 秒）。确定继续吗？",
          async () => {
            const st = await apiFetch("/api/admin/ota/apply", {
              method: "POST",
              body: JSON.stringify({
                auto_restart: true,
                download_only: false,
                expected_version: targetVer,
              }),
            });
            renderOtaState(st);
            startOtaPolling();
            showToast(`已启动下载并升级至 v${targetVer}`, "success");
          },
          { confirmLabel: "立即下载并升级", danger: false }
        );
      });
    }

    if (predownloadBtn) {
      predownloadBtn.addEventListener("click", async () => {
        const targetVer = (currentOtaState && currentOtaState.latest_version) || "";
        try {
          const st = await apiFetch("/api/admin/ota/apply", {
            method: "POST",
            body: JSON.stringify({
              auto_restart: false,
              download_only: true,
              expected_version: targetVer,
            }),
          });
          renderOtaState(st);
          startOtaPolling();
          showToast("已开始预下载并校验升级包", "info");
        } catch (err) {
          showToast(err.message, "danger");
        }
      });
    }

    if (cancelBtn) {
      cancelBtn.addEventListener("click", async () => {
        try {
          const st = await apiFetch("/api/admin/ota/cancel", { method: "POST" });
          renderOtaState(st);
          showToast("已发送取消下载请求", "info");
        } catch (err) {
          showToast(err.message, "danger");
        }
      });
    }

    if (copyCmdBtn) {
      copyCmdBtn.addEventListener("click", async () => {
        const cmd = (document.getElementById("ota-cmd-pre") || {}).textContent || "";
        if (!cmd) return;
        try {
          await navigator.clipboard.writeText(cmd);
          showToast("已复制宿主机升级命令", "success");
        } catch {
          showToast("复制失败，请手动选中复制", "warning");
        }
      });
    }

    async function saveOtaPrefs() {
      try {
        const res = await apiFetch("/api/admin/ota/settings", {
          method: "PUT",
          body: JSON.stringify({
            auto_check_enabled: Boolean(autoCheckEl && autoCheckEl.checked),
            notify_admin_on_update: Boolean(notifyAdminEl && notifyAdminEl.checked),
          }),
        });
        if (res.ota) renderOtaState(res.ota);
        showToast("在线更新偏好已保存", "success");
      } catch (err) {
        showToast(err.message, "danger");
      }
    }

    if (autoCheckEl) autoCheckEl.addEventListener("change", saveOtaPrefs);
    if (notifyAdminEl) notifyAdminEl.addEventListener("change", saveOtaPrefs);
  }

  function renderInvites(invites) {
    const tbody = document.getElementById("invites-tbody");
    tbody.replaceChildren();
    if (!Array.isArray(invites) || invites.length === 0) {
      const tr = document.createElement("tr");
      const td = document.createElement("td");
      td.colSpan = 8;
      td.className = "muted";
      td.textContent = "暂无邀请码";
      tr.append(td);
      tbody.append(tr);
      return;
    }

    for (const inv of invites) {
      const tr = document.createElement("tr");
      const th = document.createElement("th");
      th.scope = "row";
      th.className = "mono";
      th.textContent = inv.formatted_code || inv.code;
      tr.append(th);

      const daysStr = inv.duration_days > 0 ? `${inv.duration_days} 天` : "永久";
      const cells = [
        ["授权 / 天数", `${inv.plan_label || inv.plan_type} / ${daysStr}`],
        ["加密状态", inv.is_encrypted ? "✓ 20位 Ed25519" : "旧版明文"],
        ["备注", inv.note || "--"],
        ["余量", `${inv.remaining} / ${inv.max_uses}（已用 ${inv.used_count}）`],
        ["状态", inv.enabled ? "启用" : "停用"],
        ["签发 / 过期", `${(inv.issued_at || inv.created_at || "").slice(0, 10)} / ${inv.expires_at ? inv.expires_at.slice(0, 10) : "永不过期"}`],
      ];
      for (const [label, val] of cells) {
        const td = document.createElement("td");
        td.dataset.label = label;
        td.textContent = val;
        tr.append(td);
      }

      const tdAct = document.createElement("td");
      tdAct.dataset.label = "操作";
      const wrap = document.createElement("div");
      wrap.className = "btn-row";

      const copyBtn = document.createElement("button");
      copyBtn.type = "button";
      copyBtn.className = "btn-sm";
      copyBtn.textContent = "复制";
      copyBtn.addEventListener("click", async () => {
        try {
          await navigator.clipboard.writeText(inv.formatted_code || inv.code);
          showToast(`已复制邀请码 ${inv.formatted_code || inv.code}`, "success");
        } catch {
          showToast("复制失败，请手动选中复制", "warning");
        }
      });

      const toggleBtn = document.createElement("button");
      toggleBtn.type = "button";
      toggleBtn.className = "btn-sm";
      toggleBtn.textContent = inv.enabled ? "停用" : "启用";
      toggleBtn.addEventListener("click", async () => {
        try {
          await apiFetch(`/api/admin/invites/${inv.id}`, {
            method: "PATCH",
            body: JSON.stringify({ enabled: !inv.enabled }),
          });
          await loadInvites();
          showToast("邀请码状态已更新", "success");
        } catch (err) {
          showToast(err.message, "danger");
        }
      });

      const delBtn = document.createElement("button");
      delBtn.type = "button";
      delBtn.className = "btn-sm btn-danger";
      delBtn.textContent = "删除";
      delBtn.addEventListener("click", () => {
        openConfirm("删除邀请码", `确认删除邀请码 ${inv.formatted_code || inv.code} 吗？`, async () => {
          await apiFetch(`/api/admin/invites/${inv.id}`, { method: "DELETE" });
          await loadInvites();
          showToast("邀请码已删除", "success");
        });
      });

      wrap.append(copyBtn, toggleBtn, delBtn);
      tdAct.append(wrap);
      tr.append(tdAct);
      tbody.append(tr);
    }
  }

  function renderAccounts() {
    const tbody = document.getElementById("accounts-tbody");
    tbody.replaceChildren();
    const filtered = allAdminAccounts.filter((acc) => {
      if (accountFilter === "all") return true;
      if (accountFilter === "expired") return Boolean(acc.subscription_expired);
      return acc.status === accountFilter;
    });

    if (filtered.length === 0) {
      const tr = document.createElement("tr");
      const td = document.createElement("td");
      td.colSpan = 8;
      td.className = "muted";
      td.textContent = "当前筛选条件下暂无托管账号";
      tr.append(td);
      tbody.append(tr);
      return;
    }

    for (const acc of filtered) {
      const tr = document.createElement("tr");
      const th = document.createElement("th");
      th.scope = "row";
      th.textContent = acc.display_label || acc.id;
      tr.append(th);

      const subText = acc.subscription_expires_at
        ? acc.subscription_expired
          ? `${acc.plan_label}（已到期）`
          : `${acc.plan_label}（剩 ${acc.subscription_remaining_days ?? 0} 天）`
        : `${acc.plan_label || "永久"}（不限期）`;

      const statusLabels = {
        active: "正常",
        paused_by_user: "用户暂停",
        lynkco_logged_out: "已登出领克",
        auth_invalid: "待重登",
        disabled_by_admin: "已禁用",
      };
      const cells = [
        ["接入方式", `${acc.login_type}${acc.mobile_verified ? "（已绑手机）" : ""}`],
        ["授权 / 剩余", subText],
        ["状态", statusLabels[acc.status] || acc.status],
        ["错峰时段", `${acc.schedule_window} / ${acc.assigned_time}`],
        ["最近成功", `${acc.last_success_date || "无"}（${acc.last_run_status || "--"}）`],
        ["Co客积分 / 能量体 / 连签", `${acc.last_point || "--"} / ${acc.last_growth_value || "--"} / ${acc.last_continue_days ?? "--"} 天`],
      ];
      for (const [label, val] of cells) {
        const td = document.createElement("td");
        td.dataset.label = label;
        td.textContent = val;
        tr.append(td);
      }

      const tdAct = document.createElement("td");
      tdAct.dataset.label = "操作";
      const wrap = document.createElement("div");
      wrap.className = "btn-row";

      const isDisabled = acc.status === "disabled_by_admin";
      const toggleBtn = document.createElement("button");
      toggleBtn.type = "button";
      toggleBtn.className = "btn-sm";
      toggleBtn.textContent = isDisabled ? "恢复" : "禁用";
      toggleBtn.addEventListener("click", async () => {
        try {
          await apiFetch(`/api/admin/accounts/${encodeURIComponent(acc.id)}`, {
            method: "PATCH",
            body: JSON.stringify({ status: isDisabled ? "active" : "disabled_by_admin" }),
          });
          await refreshAll();
          showToast(isDisabled ? "已恢复该账号状态" : "已禁用该账号", "success");
        } catch (err) {
          showToast(err.message, "danger");
        }
      });

      const delBtn = document.createElement("button");
      delBtn.type = "button";
      delBtn.className = "btn-sm btn-danger";
      delBtn.textContent = "销毁";
      delBtn.addEventListener("click", () => {
        openConfirm(
          "物理彻底销毁账号",
          `确认强制销毁脱敏账号 ${acc.display_label} 吗？其加密凭据与日志将被永久抹除并释放名额。`,
          async () => {
            await apiFetch(`/api/admin/accounts/${encodeURIComponent(acc.id)}`, {
              method: "DELETE",
            });
            await refreshAll();
            showToast("账号已物理销毁", "success");
          }
        );
      });

      wrap.append(toggleBtn, delBtn);
      tdAct.append(wrap);
      tr.append(tdAct);
      tbody.append(tr);
    }
  }

  async function loadInvites() {
    const res = await apiFetch("/api/admin/invites");
    renderInvites(res.invites || []);
  }

  async function loadAccounts() {
    const res = await apiFetch("/api/admin/accounts");
    allAdminAccounts = res.accounts || [];
    renderAccounts();
  }

  function clearAdminEmailInputs() {
    for (const id of [
      "alert-email-preset",
      "alert-email-host",
      "alert-email-port",
      "alert-email-security",
      "alert-email-username",
      "alert-email-recipients",
      "alert-email-password",
    ]) {
      const el = document.getElementById(id);
      if (el) el.value = "";
    }
  }

  function clearAdminSensitiveDomState() {
    stopGricPolling();
    stopGricDevicePolling();
    stopOtaPolling();
    clearAdminEmailInputs();
    for (const id of [
      "alert-bark-key",
      "alert-webhook-url",
      "admin-token-input",
    ]) {
      const el = document.getElementById(id);
      if (el) el.value = "";
    }
    const pkList = document.getElementById("admin-passkeys-list");
    if (pkList) pkList.replaceChildren();
    const pkCount = document.getElementById("admin-passkey-count-pill");
    if (pkCount) pkCount.textContent = "0 个";
    const devCode = document.getElementById("gric-device-user-code");
    if (devCode) devCode.textContent = "----";
    const devBox = document.getElementById("gric-device-code-box");
    if (devBox) devBox.hidden = true;
    lastDesktopNetworkState = null;
  }

  function showAdminLogin() {
    clearAdminSensitiveDomState();
    document.getElementById("admin-login-section").hidden = false;
    document.getElementById("admin-dashboard-section").hidden = true;
    document.getElementById("btn-admin-logout").hidden = true;
  }

  async function refreshAll() {
    try {
      const ov = await apiFetch("/api/admin/overview");
      renderOverview(ov);
      await Promise.all([loadInvites(), loadAccounts(), loadAdminPasskeys(), loadDesktopNetwork()]);
    } catch (err) {
      if (err.status === 401) showAdminLogin();
      else showToast(err.message, "danger");
    }
  }

  /* ---------- Admin WebAuthn Passkeys ---------- */

  function b64uToBytes(b64u) {
    const padded = String(b64u || "").replace(/-/g, "+").replace(/_/g, "/");
    const padLen = (4 - (padded.length % 4)) % 4;
    const bin = atob(padded + "=".repeat(padLen));
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i += 1) out[i] = bin.charCodeAt(i);
    return out;
  }

  function bytesToB64u(buf) {
    const bytes = buf instanceof Uint8Array ? buf : new Uint8Array(buf);
    let bin = "";
    for (let i = 0; i < bytes.length; i += 1) bin += String.fromCharCode(bytes[i]);
    return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
  }

  function getWebAuthnSupportInfo() {
    const host = (window.location.hostname || "").toLowerCase();
    const bareHost = host.replace(/^\[|\]$/g, "");
    const portPart = window.location.port ? `:${window.location.port}` : "";
    const isIpv4 = /^(\d{1,3}\.){3}\d{1,3}$/.test(bareHost) && bareHost.split(".").every((n) => Number(n) <= 255);
    const isIpv6 = bareHost.includes(":");
    if (isIpv4 || isIpv6) {
      if (bareHost === "127.0.0.1" || bareHost === "::1") {
        return {
          supported: false,
          hint: `当前为 ${host}，WebAuthn 不支持 IP 地址，请改用 http://localhost${portPart} 或 HTTPS 域名访问以启用 Windows Hello / Passkey。`,
        };
      }
      return {
        supported: false,
        hint: `当前地址为 IP（${host}），WebAuthn 不支持 IP 地址（即使使用 HTTPS），请改用 http://localhost${portPart} 或 HTTPS 域名访问以启用 Windows Hello / Passkey。`,
      };
    }
    const hasApi = typeof window.PublicKeyCredential === "function" && Boolean(navigator.credentials);
    if (window.isSecureContext && hasApi) return { supported: true, hint: "" };
    if (!window.isSecureContext) {
      return {
        supported: false,
        hint: `当前 HTTP 连接非安全上下文，请改用 http://localhost${portPart} 或 HTTPS 域名访问以启用 Passkey。`,
      };
    }
    return { supported: false, hint: "当前浏览器不支持 WebAuthn 通行密钥，请使用管理员令牌登录。" };
  }

  function prepareCreationOptions(opts) {
    const pub = Object.assign({}, opts);
    pub.challenge = b64uToBytes(opts.challenge);
    if (opts.user && opts.user.id) pub.user = Object.assign({}, opts.user, { id: b64uToBytes(opts.user.id) });
    if (Array.isArray(opts.excludeCredentials)) {
      pub.excludeCredentials = opts.excludeCredentials.map((c) => Object.assign({}, c, { id: b64uToBytes(c.id) }));
    }
    return pub;
  }

  function prepareRequestOptions(opts) {
    const pub = Object.assign({}, opts);
    pub.challenge = b64uToBytes(opts.challenge);
    if (Array.isArray(opts.allowCredentials)) {
      pub.allowCredentials = opts.allowCredentials.map((c) => Object.assign({}, c, { id: b64uToBytes(c.id) }));
    }
    return pub;
  }

  function serializeRegistrationCredential(cred) {
    const resp = cred.response || {};
    const out = {
      id: cred.id,
      rawId: bytesToB64u(cred.rawId),
      type: cred.type,
      response: {
        clientDataJSON: bytesToB64u(resp.clientDataJSON),
        attestationObject: bytesToB64u(resp.attestationObject),
      },
      clientExtensionResults: cred.getClientExtensionResults ? cred.getClientExtensionResults() : {},
    };
    if (cred.authenticatorAttachment) out.authenticatorAttachment = cred.authenticatorAttachment;
    if (typeof resp.getTransports === "function") {
      try {
        out.response.transports = resp.getTransports();
      } catch {
        // ignore
      }
    }
    return out;
  }

  function serializeAuthenticationCredential(cred) {
    const resp = cred.response || {};
    const out = {
      id: cred.id,
      rawId: bytesToB64u(cred.rawId),
      type: cred.type,
      response: {
        clientDataJSON: bytesToB64u(resp.clientDataJSON),
        authenticatorData: bytesToB64u(resp.authenticatorData),
        signature: bytesToB64u(resp.signature),
      },
      clientExtensionResults: cred.getClientExtensionResults ? cred.getClientExtensionResults() : {},
    };
    if (resp.userHandle) out.response.userHandle = bytesToB64u(resp.userHandle);
    if (cred.authenticatorAttachment) out.authenticatorAttachment = cred.authenticatorAttachment;
    return out;
  }

  function renderAdminPasskeys(creds) {
    const wrap = document.getElementById("admin-passkeys-list");
    const countPill = document.getElementById("admin-passkey-count-pill");
    if (!wrap) return;
    wrap.replaceChildren();
    const list = Array.isArray(creds) ? creds : [];
    if (countPill) countPill.textContent = `${list.length} 个`;
    if (list.length === 0) {
      const p = document.createElement("p");
      p.className = "hint";
      p.style.margin = "0";
      p.textContent = "尚未绑定管理员通行密钥。";
      wrap.append(p);
      return;
    }
    for (const c of list) {
      const row = document.createElement("div");
      row.className = "passkey-item";
      const info = document.createElement("div");
      info.className = "passkey-item-info";
      const title = document.createElement("div");
      title.className = "passkey-item-title";
      const labelSpan = document.createElement("span");
      labelSpan.textContent = c.label || "管理员通行密钥";
      title.append(labelSpan);
      const meta = document.createElement("div");
      meta.className = "passkey-item-meta mono";
      const createdShort = String(c.created_at || "").replace("T", " ").slice(0, 19) || "--";
      const usedShort = c.last_used_at ? String(c.last_used_at).replace("T", " ").slice(0, 19) : "从未使用";
      meta.textContent = `绑定：${createdShort} · 最近使用：${usedShort} · 计数：${c.sign_count ?? 0}`;
      info.append(title, meta);

      const delBtn = document.createElement("button");
      delBtn.type = "button";
      delBtn.className = "btn-sm btn-danger";
      delBtn.textContent = "移除";
      delBtn.addEventListener("click", () => {
        openConfirm("移除管理员通行密钥", `确认移除「${c.label || "管理员通行密钥"}」吗？`, async () => {
          await apiFetch(`/api/admin/webauthn/credentials/${encodeURIComponent(c.id)}`, { method: "DELETE" });
          showToast("已移除管理员通行密钥", "success");
          await loadAdminPasskeys();
        });
      });
      row.append(info, delBtn);
      wrap.append(row);
    }
  }

  async function loadAdminPasskeys() {
    try {
      const res = await apiFetch("/api/admin/webauthn/credentials");
      renderAdminPasskeys(res.credentials || []);
    } catch {
      // ignore
    }
  }

  function bindAdminPasskeyControls() {
    const support = getWebAuthnSupportInfo();
    const loginBtn = document.getElementById("btn-admin-passkey-login");
    const loginHint = document.getElementById("admin-passkey-hint");
    const regBtn = document.getElementById("btn-admin-passkey-register");
    const regHint = document.getElementById("admin-passkey-sec-hint");

    if (loginBtn) loginBtn.disabled = !support.supported;
    if (loginHint) {
      loginHint.textContent = support.hint;
      loginHint.hidden = support.supported;
    }
    if (regBtn) regBtn.disabled = !support.supported;
    if (regHint) {
      regHint.textContent = support.hint;
      regHint.hidden = support.supported;
    }

    if (loginBtn) {
      loginBtn.addEventListener("click", async () => {
        const curSupport = getWebAuthnSupportInfo();
        if (!curSupport.supported) {
          showToast(curSupport.hint || "当前环境不支持 Passkey", "warning");
          return;
        }
        const rememberMe = Boolean(document.getElementById("admin-remember-me")?.checked ?? true);
        loginBtn.disabled = true;
        try {
          const optsRes = await apiFetch("/api/admin/webauthn/login/options", {
            method: "POST",
            body: JSON.stringify({}),
          });
          const assertion = await navigator.credentials.get({
            publicKey: prepareRequestOptions(optsRes.options),
          });
          if (!assertion) throw new Error("未获取到通行密钥验证凭据");
          await apiFetch("/api/admin/webauthn/login/verify", {
            method: "POST",
            body: JSON.stringify({
              challenge_id: optsRes.challenge_id,
              credential: serializeAuthenticationCredential(assertion),
              remember_me: rememberMe,
            }),
          });
          showToast(rememberMe ? "Passkey 登录成功（已保持 30 天登录态）" : "Passkey 登录成功", "success");
          await refreshAll();
          syncTabFromHash();
        } catch (err) {
          if (err && err.name === "NotAllowedError") {
            showToast("已取消 Windows Hello / Passkey 验证", "info");
          } else {
            showToast(err.message || "Passkey 登录失败", "danger");
          }
        } finally {
          loginBtn.disabled = !getWebAuthnSupportInfo().supported;
        }
      });
    }

    if (regBtn) {
      regBtn.addEventListener("click", async () => {
        const curSupport = getWebAuthnSupportInfo();
        if (!curSupport.supported) {
          showToast(curSupport.hint || "当前环境不支持 Passkey", "warning");
          return;
        }
        const labelEl = document.getElementById("admin-passkey-label");
        const label = (labelEl?.value || "").trim();
        regBtn.disabled = true;
        try {
          const optsRes = await apiFetch("/api/admin/webauthn/register/options", {
            method: "POST",
            body: JSON.stringify({ label }),
          });
          const cred = await navigator.credentials.create({
            publicKey: prepareCreationOptions(optsRes.options),
          });
          if (!cred) throw new Error("未创建通行密钥");
          await apiFetch("/api/admin/webauthn/register/verify", {
            method: "POST",
            body: JSON.stringify({
              challenge_id: optsRes.challenge_id,
              credential: serializeRegistrationCredential(cred),
              label,
            }),
          });
          if (labelEl) labelEl.value = "";
          showToast("管理员通行密钥绑定成功", "success");
          await loadAdminPasskeys();
        } catch (err) {
          if (err && err.name === "NotAllowedError") {
            showToast("已取消通行密钥绑定", "info");
          } else {
            showToast(err.message || "绑定通行密钥失败", "danger");
          }
        } finally {
          regBtn.disabled = !getWebAuthnSupportInfo().supported;
        }
      });
    }
  }

  /* ---------- Desktop Network Settings ---------- */

  function renderDesktopNetwork(net) {
    if (!net) return;
    lastDesktopNetworkState = net;
    const modePill = document.getElementById("desktop-mode-pill");
    const banner = document.getElementById("desktop-localhost-banner");
    const pubEl = document.getElementById("desktop-public-url");
    const lanEl = document.getElementById("desktop-lan-url");
    const sugEl = document.getElementById("desktop-suggested-url");
    const lanBox = document.getElementById("desktop-lan-access");
    const extInput = document.getElementById("desktop-external-url");

    if (modePill) {
      modePill.textContent = net.desktop_mode ? `桌面监听 · :${net.port || 8100}` : "服务端部署模式";
      modePill.className = net.desktop_mode ? "pill pill-brand" : "pill";
    }
    if (banner) banner.hidden = !net.suggest_localhost_switch;
    if (pubEl) pubEl.textContent = net.public_base_url || "未设置";
    if (lanEl) lanEl.textContent = net.lan_url ? `${net.lan_url}${net.lan_access ? "（已开启）" : "（未开启）"}` : "未检测到内网 IP";
    if (sugEl) sugEl.textContent = net.suggested_link_base_url || "--";
    if (lanBox) lanBox.checked = Boolean(net.lan_access);
    if (extInput) extInput.value = net.external_url || "";
  }

  async function loadDesktopNetwork() {
    try {
      const res = await apiFetch("/api/admin/desktop/network");
      renderDesktopNetwork(res);
    } catch {
      // ignore
    }
  }

  function bindDesktopNetworkControls() {
    const switchBtn = document.getElementById("btn-switch-localhost");
    const lanBox = document.getElementById("desktop-lan-access");
    const saveBtn = document.getElementById("btn-desktop-network-save");
    const clearBtn = document.getElementById("btn-desktop-external-clear");
    const extInput = document.getElementById("desktop-external-url");

    async function patchNet(payload, okMsg) {
      const res = await apiFetch("/api/admin/desktop/network", {
        method: "PATCH",
        body: JSON.stringify(payload),
      });
      renderDesktopNetwork(res);
      const extra = res.restart_scheduled ? "（监听服务正在平滑重启）" : "";
      showToast(`${okMsg}${extra}`, "success");
      return res;
    }

    if (switchBtn) {
      switchBtn.addEventListener("click", async () => {
        try {
          const res = await patchNet({ switch_to_localhost: true }, "已切换至 localhost");
          if (res.localhost_url) {
            showToast(`已切换默认地址为 ${res.localhost_url}，请使用该地址访问以启用 Passkey`, "success");
          }
        } catch (err) {
          showToast(err.message || "切换失败", "danger");
        }
      });
    }

    if (lanBox) {
      lanBox.addEventListener("change", async () => {
        try {
          await patchNet(
            { lan_access: Boolean(lanBox.checked) },
            lanBox.checked ? "已开启局域网访问" : "已关闭局域网访问"
          );
        } catch (err) {
          lanBox.checked = Boolean(lastDesktopNetworkState && lastDesktopNetworkState.lan_access);
          showToast(err.message || "更新局域网开关失败", "danger");
        }
      });
    }

    if (saveBtn) {
      saveBtn.addEventListener("click", async () => {
        const val = (extInput?.value || "").trim();
        try {
          await patchNet({ external_url: val }, val ? "已保存外网访问地址" : "已清空外网访问地址");
        } catch (err) {
          showToast(err.message || "保存外网地址失败", "danger");
        }
      });
    }

    if (clearBtn) {
      clearBtn.addEventListener("click", async () => {
        try {
          await patchNet({ external_url: "" }, "已清空外网访问地址");
        } catch (err) {
          showToast(err.message || "清空外网地址失败", "danger");
        }
      });
    }
  }

  function syncThemeButtons() {
    const pref = window.LkyTheme ? window.LkyTheme.getPreference() : "system";
    document.querySelectorAll(".theme-opt-btn").forEach((btn) => {
      btn.setAttribute("aria-pressed", btn.dataset.themePref === pref ? "true" : "false");
    });
  }

  function renderAdminAlertStatus(st) {
    const barkPill = document.getElementById("alert-bark-pill");
    const whPill = document.getElementById("alert-webhook-pill");
    const clearBarkBtn = document.getElementById("btn-clear-alert-bark");
    const clearWhBtn = document.getElementById("btn-clear-alert-webhook");
    const groupInput = document.getElementById("alert-bark-group");
    if (!barkPill || !whPill) return;

    if (st.bark_configured) {
      const srcLabel = st.bark_source === "db" ? "后台已配置" : "环境变量";
      barkPill.textContent = `Bark：已开启（${srcLabel}）`;
      barkPill.className = "pill pill-success";
      if (clearBarkBtn) clearBarkBtn.hidden = st.bark_source !== "db";
    } else {
      barkPill.textContent = "Bark：未配置";
      barkPill.className = "pill";
      if (clearBarkBtn) clearBarkBtn.hidden = true;
    }

    if (st.webhook_configured) {
      const chanMap = { feishu: "飞书", dingtalk: "钉钉", wecom: "企业微信" };
      const ch = chanMap[st.webhook_channel] || "Webhook";
      const srcLabel = st.webhook_source === "db" ? "后台" : "环境变量";
      whPill.textContent = `${ch}：已开启（${srcLabel}）`;
      whPill.className = "pill pill-success";
      if (clearWhBtn) clearWhBtn.hidden = st.webhook_source !== "db";
    } else {
      whPill.textContent = "机器人：未配置";
      whPill.className = "pill";
      if (clearWhBtn) clearWhBtn.hidden = true;
    }

    if (groupInput) groupInput.value = st.bark_group || "轻云签运维";
    const emailPwdInput = document.getElementById("alert-email-password");
    if (emailPwdInput) emailPwdInput.value = "";

    const emailPill = document.getElementById("alert-email-pill");
    const emailMeta = document.getElementById("alert-email-summary-meta");
    const emailSum = document.getElementById("alert-email-summary");
    const clearEmailBtn = document.getElementById("btn-clear-alert-email");
    const email = st.email || {};
    if (email.configured) {
      if (emailPill) {
        emailPill.textContent = "邮箱：已开启";
        emailPill.className = "pill pill-success";
      }
      if (emailMeta) emailMeta.textContent = "已配置（加密）";
      if (clearEmailBtn) clearEmailBtn.hidden = false;
      if (emailSum) {
        const recs = Array.isArray(email.recipients_masked) ? email.recipients_masked.join(", ") : "--";
        emailSum.textContent = `${email.preset || "SMTP"} · ${email.host || "--"}:${email.port || "--"} (${(email.security || "").toUpperCase()}) · 发件 ${email.username_masked || "--"} · 收件 ${recs} · 授权码${email.has_password ? "已加密" : "未设置"}`;
      }
    } else {
      if (emailPill) {
        emailPill.textContent = "邮箱：未配置";
        emailPill.className = "pill";
      }
      if (emailMeta) emailMeta.textContent = "未配置";
      if (clearEmailBtn) clearEmailBtn.hidden = true;
      if (emailSum) emailSum.textContent = "留空不修改；保存后密文永不回传。";
    }
  }

  function bindAdminAlertControls() {
    const form = document.getElementById("admin-alert-form");
    const testBtn = document.getElementById("btn-test-alert");
    const clearBarkBtn = document.getElementById("btn-clear-alert-bark");
    const clearWhBtn = document.getElementById("btn-clear-alert-webhook");
    const clearEmailBtn = document.getElementById("btn-clear-alert-email");
    const emailPresetSel = document.getElementById("alert-email-preset");
    if (!form) return;

    if (emailPresetSel) {
      emailPresetSel.addEventListener("change", () => {
        const defs = EMAIL_PRESET_DEFAULTS[emailPresetSel.value];
        if (!defs) return;
        const hostEl = document.getElementById("alert-email-host");
        const portEl = document.getElementById("alert-email-port");
        const secEl = document.getElementById("alert-email-security");
        if (defs.host && hostEl) hostEl.value = defs.host;
        if (defs.port && portEl) portEl.value = defs.port;
        if (defs.security && secEl) secEl.value = defs.security;
      });
    }

    form.addEventListener("submit", async (e) => {
      e.preventDefault();
      if (!form.reportValidity()) return;
      const barkInput = document.getElementById("alert-bark-key");
      const whInput = document.getElementById("alert-webhook-url");
      const payload = {
        bark_group: document.getElementById("alert-bark-group").value.trim(),
      };
      // 支持用户直接粘贴完整 https://api.day.app/<KEY>/... 自动提取 Key
      let barkVal = barkInput.value.trim();
      if (barkVal && /^https?:\/\/api\.day\.app\//i.test(barkVal)) {
        try {
          const parsed = new URL(barkVal);
          const firstSeg = parsed.pathname.split("/").filter(Boolean)[0] || "";
          if (firstSeg) barkVal = firstSeg;
        } catch {
          // 保持原值由后端校验提示
        }
      }
      if (barkVal) payload.bark_key = barkVal;
      const whVal = whInput.value.trim();
      if (whVal) payload.webhook_url = whVal;

      const emailPairs = [
        ["alert-email-preset", "email_preset"],
        ["alert-email-host", "email_host"],
        ["alert-email-security", "email_security"],
        ["alert-email-username", "email_username"],
        ["alert-email-password", "email_password"],
        ["alert-email-recipients", "email_recipients"],
      ];
      for (const [id, key] of emailPairs) {
        const val = (document.getElementById(id)?.value || "").trim();
        if (val) payload[key] = val;
      }
      const emailPortRaw = (document.getElementById("alert-email-port")?.value || "").trim();
      if (emailPortRaw !== "") {
        const p = Number.parseInt(emailPortRaw, 10);
        if (!Number.isNaN(p)) payload.email_port = p;
      }

      try {
        const res = await apiFetch("/api/admin/alert-channels", {
          method: "PUT",
          body: JSON.stringify(payload),
        });
        barkInput.value = "";
        whInput.value = "";
        clearAdminEmailInputs();
        renderAdminAlertStatus(res.admin_alert || {});
        showToast("管理员运维告警通道已加密保存（密文不回传），可立即点「发送测试告警」验证", "success");
      } catch (err) {
        showToast(err.message, "danger");
      }
    });

    if (clearEmailBtn) {
      clearEmailBtn.addEventListener("click", () => {
        openConfirm("清空邮箱告警", "确认清空后台保存的管理员 SMTP 邮箱告警配置吗？", async () => {
          const res = await apiFetch("/api/admin/alert-channels", {
            method: "PUT",
            body: JSON.stringify({ clear_email: true }),
          });
          clearAdminEmailInputs();
          renderAdminAlertStatus(res.admin_alert || {});
          showToast("已清空后台邮箱告警通道", "success");
        });
      });
    }

    if (testBtn) {
      testBtn.addEventListener("click", async () => {
        const orig = testBtn.textContent;
        testBtn.disabled = true;
        testBtn.textContent = "推送中…";
        try {
          const res = await apiFetch("/api/admin/alert-channels/test", { method: "POST" });
          const chs = (res.result && res.result.channels) || {};
          const errs = Object.entries(chs)
            .filter(([, v]) => v && v.error)
            .map(([k, v]) => `${k}: ${v.error}`);
          if (errs.length > 0) {
            showToast(`测试告警部分异常：${errs.join("；")}`, "warning");
          } else {
            showToast("测试告警已发出，请查看手机锁屏 / 群聊 / 告警邮箱！", "success");
          }
        } catch (err) {
          showToast(err.message, "danger");
        } finally {
          testBtn.disabled = false;
          testBtn.textContent = orig;
        }
      });
    }

    if (clearBarkBtn) {
      clearBarkBtn.addEventListener("click", () => {
        openConfirm("清空 Bark 告警", "确认清空后台保存的 Bark 推送 Key 吗？", async () => {
          const res = await apiFetch("/api/admin/alert-channels", {
            method: "PUT",
            body: JSON.stringify({ clear_bark: true }),
          });
          renderAdminAlertStatus(res.admin_alert || {});
          showToast("已清空后台 Bark 告警通道", "success");
        });
      });
    }

    if (clearWhBtn) {
      clearWhBtn.addEventListener("click", () => {
        openConfirm("清空机器人告警", "确认清空后台保存的群机器人 Webhook 吗？", async () => {
          const res = await apiFetch("/api/admin/alert-channels", {
            method: "PUT",
            body: JSON.stringify({ clear_webhook: true }),
          });
          renderAdminAlertStatus(res.admin_alert || {});
          showToast("已清空后台群机器人告警通道", "success");
        });
      });
    }
  }

  function bindEvents() {
    bindPasswordToggles();
    bindAdminAlertControls();
    bindOtaControls();
    bindAdminRemoteControlToggle();
    bindAdminInviteToggle();
    bindSetupWizard();
    bindGricDeviceControls();
    bindAdminPasskeyControls();
    bindDesktopNetworkControls();

    // Theme controls
    syncThemeButtons();
    window.addEventListener("lky:theme-change", syncThemeButtons);
    document.querySelectorAll(".theme-opt-btn").forEach((btn) => {
      btn.addEventListener("click", () => {
        if (window.LkyTheme) window.LkyTheme.setPreference(btn.dataset.themePref);
      });
    });

    // Admin workspace tabs
    const tabs = Array.from(document.querySelectorAll(".workspace-tab"));
    tabs.forEach((tab, idx) => {
      tab.addEventListener("click", () => activateAdminTab(tab.id));
      tab.addEventListener("keydown", (e) => {
        if (e.key === "ArrowRight") {
          const next = tabs[(idx + 1) % tabs.length];
          next.focus();
          activateAdminTab(next.id);
        } else if (e.key === "ArrowLeft") {
          const prev = tabs[(idx - 1 + tabs.length) % tabs.length];
          prev.focus();
          activateAdminTab(prev.id);
        }
      });
    });

    // Account filter pills
    document.querySelectorAll(".adm-acc-filter").forEach((pill) => {
      pill.addEventListener("click", () => {
        accountFilter = pill.dataset.filter || "all";
        document.querySelectorAll(".adm-acc-filter").forEach((p) => {
          p.setAttribute("aria-pressed", p === pill ? "true" : "false");
        });
        renderAccounts();
      });
    });

    // Plan type -> default days auto sync
    document.getElementById("inv-plan-type").addEventListener("change", (e) => {
      const plan = e.target.value;
      const daysInput = document.getElementById("inv-duration-days");
      if (plan in PLAN_DEFAULT_DAYS) {
        daysInput.value = String(PLAN_DEFAULT_DAYS[plan]);
      }
    });

    // Copy public key PEM
    document.getElementById("btn-copy-pubkey").addEventListener("click", async () => {
      if (!latestPublicKeyPem) return;
      try {
        await navigator.clipboard.writeText(latestPublicKeyPem);
        showToast("已复制 Ed25519 公钥 PEM", "success");
      } catch {
        showToast("复制失败", "warning");
      }
    });

    document.getElementById("admin-login-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      const rememberBox = document.getElementById("admin-remember-me");
      const rememberMe = Boolean(rememberBox && rememberBox.checked);
      try {
        await apiFetch("/api/admin/login", {
          method: "POST",
          body: JSON.stringify({
            token: document.getElementById("admin-token-input").value.trim(),
            remember_me: rememberMe,
          }),
        });
        document.getElementById("admin-token-input").value = "";
        showToast(rememberMe ? "管理员登录成功（已保持 30 天登录态）" : "管理员登录成功", "success");
        await refreshAll();
        syncTabFromHash();
      } catch (err) {
        showToast(err.message, "danger");
      }
    });

    document.getElementById("btn-admin-logout").addEventListener("click", async () => {
      try {
        await apiFetch("/api/admin/logout", { method: "POST" });
        clearAdminSensitiveDomState();
        showToast("已退出管理员会话", "info");
        await refreshAll();
      } catch (err) {
        showToast(err.message, "danger");
      }
    });

    document.getElementById("btn-refresh-overview").addEventListener("click", refreshAll);
    document.getElementById("btn-refresh-accounts").addEventListener("click", () =>
      loadAccounts().catch((e) => showToast(e.message, "danger"))
    );

    document.getElementById("btn-resume-scheduler").addEventListener("click", async () => {
      try {
        await apiFetch("/api/admin/settings", {
          method: "PUT",
          body: JSON.stringify({ scheduler_paused: false }),
        });
        await refreshAll();
        showToast("已清空熔断原因并恢复后台调度", "success");
      } catch (err) {
        showToast(err.message, "danger");
      }
    });

    document.getElementById("btn-refresh-cdn").addEventListener("click", async () => {
      const btn = document.getElementById("btn-refresh-cdn");
      btn.disabled = true;
      try {
        const res = await apiFetch("/api/admin/secrets/refresh-cdn", { method: "POST" });
        await refreshAll();
        showToast(`CDN 提取成功（APK ${res.apk_version || "最新"}，下载 ${res.downloaded_bytes ?? 0} B）`, "success");
      } catch (err) {
        showToast(err.message, "danger");
      } finally {
        btn.disabled = false;
      }
    });

    document.getElementById("manual-secrets-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      const payload = {};
      const fields = [
        ["sec-raw-json", "raw_json"],
        ["sec-key", "nativeAppKey"],
        ["sec-secret", "nativeAppSecret"],
        ["sec-native-code", "nativeAppCode"],
        ["sec-login-code", "loginAppCode"],
        ["sec-gric-secret", "gricSecret"],
        ["sec-lynkco-appsecret", "lynkcoAppsecret"],
      ];
      for (const [id, key] of fields) {
        const val = document.getElementById(id).value.trim();
        if (val) payload[key] = val;
      }
      try {
        await apiFetch("/api/admin/secrets/manual", {
          method: "PUT",
          body: JSON.stringify(payload),
        });
        for (const [id] of fields) document.getElementById(id).value = "";
        await refreshAll();
        showToast("应用级签名密钥已加密入库", "success");
      } catch (err) {
        showToast(err.message, "danger");
      }
    });

    const clearGricBtnEl = document.getElementById("btn-clear-gric-secret");
    if (clearGricBtnEl) {
      clearGricBtnEl.addEventListener("click", async () => {
        try {
          await apiFetch("/api/admin/secrets/manual", {
            method: "PUT",
            body: JSON.stringify({ clear_gric_secret: true }),
          });
          await refreshAll();
          showToast("已清空后台保存的 GRIC 车联密钥", "success");
        } catch (err) {
          showToast(err.message, "danger");
        }
      });
    }
    const clearAppSecBtnEl = document.getElementById("btn-clear-lynkco-appsecret");
    if (clearAppSecBtnEl) {
      clearAppSecBtnEl.addEventListener("click", async () => {
        try {
          await apiFetch("/api/admin/secrets/manual", {
            method: "PUT",
            body: JSON.stringify({ clear_lynkco_appsecret: true }),
          });
          await refreshAll();
          showToast("已清空后台保存的 access-code appsecret", "success");
        } catch (err) {
          showToast(err.message, "danger");
        }
      });
    }

    // 声明式剪贴板复制按钮（Invoker Commands + 渐进降级 + 状态气泡）
    const copyTimers = new WeakMap();
    let lastCopyMessage = "";

    function legacyCopyText(text) {
      const prevFocus = document.activeElement;
      const field = document.createElement("textarea");
      field.value = text;
      field.setAttribute("readonly", "");
      field.style.position = "fixed";
      field.style.insetBlockStart = "0";
      field.style.opacity = "0";
      document.body.append(field);
      field.select();
      try {
        return document.execCommand("copy");
      } catch {
        return false;
      } finally {
        field.remove();
        if (prevFocus && typeof prevFocus.focus === "function") {
          prevFocus.focus({ preventScroll: true });
        }
      }
    }

    function reportCopyFeedback(button, ok) {
      const tip = button.nextElementSibling;
      clearTimeout(copyTimers.get(button));
      button.removeAttribute("data-copied");
      button.removeAttribute("data-failed");
      let msg = ok ? "已复制" : "复制失败";
      if (msg === lastCopyMessage) msg += "\u00A0";
      lastCopyMessage = msg;
      if (tip) tip.textContent = "";
      void button.offsetWidth;
      button.setAttribute(ok ? "data-copied" : "data-failed", "");
      requestAnimationFrame(() => {
        if (tip) tip.textContent = msg;
      });
      copyTimers.set(
        button,
        setTimeout(() => {
          button.removeAttribute("data-copied");
          button.removeAttribute("data-failed");
          if (tip) tip.textContent = "";
        }, 2000)
      );
    }

    async function copyFromTarget(button, target) {
      if (!button || !target) return;
      const text = target.matches("input, textarea")
        ? String(target.value || "")
        : String(target.innerText || "").trim();
      if (!text) return;
      try {
        if (!navigator.clipboard || typeof navigator.clipboard.writeText !== "function") {
          throw new Error("clipboard_unavailable");
        }
        await navigator.clipboard.writeText(text);
        reportCopyFeedback(button, true);
      } catch {
        reportCopyFeedback(button, legacyCopyText(text));
      }
    }

    document.addEventListener(
      "command",
      (event) => {
        if (event.command === "--copy" && event.source && event.target) {
          copyFromTarget(event.source, event.target);
        }
      },
      true
    );
    if (!("CommandEvent" in window)) {
      document.addEventListener("click", (event) => {
        if (event.defaultPrevented) return;
        const button = event.target.closest('button[command="--copy"]');
        if (!button) return;
        const target = document.getElementById(button.getAttribute("commandfor") || "");
        if (target) copyFromTarget(button, target);
      });
    }

    // GRIC 密钥云端自动提取（L2 一键后台自动回收 / L1 免 Token 一次性 X25519 信封）
    const gricAutoBtn = document.getElementById("btn-gric-auto-extract");
    if (gricAutoBtn) {
      gricAutoBtn.addEventListener("click", async () => {
        gricAutoBtn.disabled = true;
        const apiSelect = document.getElementById("gric-sysimg-api");
        const sysimgApi = (apiSelect && apiSelect.value) ? apiSelect.value : "31";
        try {
          const res = await apiFetch("/api/admin/secrets/gric-extract/start", {
            method: "POST",
            body: JSON.stringify({ mode: "auto", sysimg_api: sysimgApi }),
          });
          renderGricExtractState(res);
          showToast("已派发云端无头模拟器提取任务（可关闭此页，后台将自动回收加密入库）", "success");
        } catch (err) {
          const detailsEl = document.getElementById("gric-gh-config-details");
          if (detailsEl && err.message && err.message.includes("PAT")) {
            detailsEl.open = true;
          }
          showToast(err.message, "warning");
        } finally {
          gricAutoBtn.disabled = false;
        }
      });
    }

    const gricManualBtn = document.getElementById("btn-gric-manual-seal");
    if (gricManualBtn) {
      gricManualBtn.addEventListener("click", async () => {
        try {
          const res = await apiFetch("/api/admin/secrets/gric-extract/start", {
            method: "POST",
            body: JSON.stringify({ mode: "manual" }),
          });
          renderGricExtractState(res);
          showToast("已生成一次性 X25519 公钥与 Nonce（私钥仅留内存 30 分钟）", "success");
        } catch (err) {
          showToast(err.message, "danger");
        }
      });
    }

    const gricCancelBtn = document.getElementById("btn-gric-extract-cancel");
    if (gricCancelBtn) {
      gricCancelBtn.addEventListener("click", async () => {
        try {
          const res = await apiFetch("/api/admin/secrets/gric-extract/cancel", { method: "POST" });
          renderGricExtractState(res);
          showToast("已取消提取并销毁内存私钥", "info");
        } catch (err) {
          showToast(err.message, "danger");
        }
      });
    }

    const gricUnsealForm = document.getElementById("gric-unseal-form");
    if (gricUnsealForm) {
      gricUnsealForm.addEventListener("submit", async (e) => {
        e.preventDefault();
        if (!gricUnsealForm.reportValidity()) return;
        const input = document.getElementById("gric-sealed-input");
        try {
          const res = await apiFetch("/api/admin/secrets/gric-extract/unseal", {
            method: "POST",
            body: JSON.stringify({ sealed_envelope: input.value.trim() }),
          });
          input.value = "";
          renderGricExtractState(res);
          await refreshAll();
          showToast("GRIC 密钥已端到端解密并加密入库！", "success");
        } catch (err) {
          showToast(err.message, "danger");
        }
      });
    }

    const gricCfgForm = document.getElementById("gric-gh-config-form");
    if (gricCfgForm) {
      gricCfgForm.addEventListener("submit", async (e) => {
        e.preventDefault();
        const payload = {
          github_repo: document.getElementById("gric-gh-repo").value.trim(),
          github_ref: document.getElementById("gric-gh-ref").value.trim(),
        };
        const patInput = document.getElementById("gric-gh-pat");
        if (patInput.value.trim()) payload.github_pat = patInput.value.trim();
        try {
          await apiFetch("/api/admin/secrets/gric-extract/config", {
            method: "PUT",
            body: JSON.stringify(payload),
          });
          patInput.value = "";
          const st = await apiFetch("/api/admin/secrets/gric-extract/status");
          renderGricExtractState(st);
          showToast("GitHub 云端提取配置已加密保存", "success");
        } catch (err) {
          showToast(err.message, "danger");
        }
      });
    }

    const clearGricPatBtn = document.getElementById("btn-clear-gric-pat");
    if (clearGricPatBtn) {
      clearGricPatBtn.addEventListener("click", async () => {
        try {
          await apiFetch("/api/admin/secrets/gric-extract/config", {
            method: "PUT",
            body: JSON.stringify({ clear_pat: true }),
          });
          const st = await apiFetch("/api/admin/secrets/gric-extract/status");
          renderGricExtractState(st);
          showToast("已清空后台保存的 GitHub PAT", "success");
        } catch (err) {
          showToast(err.message, "danger");
        }
      });
    }

    // 手机端安全配对同步（离线 6 位加密码 / 在线 HTTPS 单次扫码）
    const pairHint = document.getElementById("mobile-pair-hint");
    const pairResult = document.getElementById("mobile-pair-result");
    const pairQrImg = document.getElementById("mobile-pair-qr");
    const pairPinWrap = document.getElementById("mobile-pair-pin-wrap");
    const pairPinEl = document.getElementById("mobile-pair-pin");
    const pairMetaEl = document.getElementById("mobile-pair-meta");
    const pairTokenOut = document.getElementById("mobile-pair-token-out");

    function clearMobilePairView() {
      if (pairQrImg) pairQrImg.removeAttribute("src");
      if (pairPinEl) pairPinEl.textContent = "";
      if (pairPinWrap) pairPinWrap.hidden = true;
      if (pairMetaEl) pairMetaEl.textContent = "";
      if (pairTokenOut) pairTokenOut.value = "";
      if (pairResult) pairResult.hidden = true;
    }

    async function requestMobilePair(mode) {
      const incGric = Boolean(document.getElementById("pair-inc-gric")?.checked);
      const incApp = Boolean(document.getElementById("pair-inc-app")?.checked);
      if (pairHint) {
        pairHint.hidden = true;
        pairHint.textContent = "";
      }
      if (!incGric && !incApp) {
        showToast("请至少勾选一项要同步的密钥", "warning");
        return;
      }
      try {
        const res = await apiFetch("/api/admin/mobile-pair/create", {
          method: "POST",
          body: JSON.stringify({
            mode,
            include_gric_secret: incGric,
            include_app_secrets: incApp,
          }),
        });
        const keysText = Array.isArray(res.included_keys) ? res.included_keys.join("、") : "";
        if (pairQrImg) pairQrImg.src = res.qr_data_uri || "";
        if (res.mode === "offline") {
          if (pairPinEl) pairPinEl.textContent = res.pin || "";
          if (pairPinWrap) pairPinWrap.hidden = false;
          if (pairTokenOut) pairTokenOut.value = res.pair_token || "";
          if (pairMetaEl) pairMetaEl.textContent = `离线加密模式 · 将同步：${keysText || "无"}`;
          showToast("已生成离线加密二维码与 6 位配对码", "success");
        } else {
          if (pairPinEl) pairPinEl.textContent = "";
          if (pairPinWrap) pairPinWrap.hidden = true;
          if (pairTokenOut) pairTokenOut.value = res.pair_uri || "";
          if (pairMetaEl) pairMetaEl.textContent = `在线单次模式（${res.expires_in_sec || 300} 秒内有效，扫一次即作废）· 将同步：${keysText || "无"}`;
          showToast("已生成在线免输码配对二维码（5 分钟单次有效）", "success");
        }
        if (pairResult) pairResult.hidden = false;
      } catch (err) {
        clearMobilePairView();
        const msg = err && err.message ? err.message : "生成配对二维码失败";
        if (pairHint && mode === "online") {
          pairHint.textContent = `${msg}（当前若为本机 Windows 桌面版或 http:// 内网地址，请点击左侧「生成离线加密二维码」，或先为服务端配置 HTTPS public_base_url。）`;
          pairHint.hidden = false;
        }
        showToast(msg, "danger");
      }
    }

    const btnPairOffline = document.getElementById("btn-mobile-pair-offline");
    if (btnPairOffline) {
      btnPairOffline.addEventListener("click", () => requestMobilePair("offline"));
    }
    const btnPairOnline = document.getElementById("btn-mobile-pair-online");
    if (btnPairOnline) {
      btnPairOnline.addEventListener("click", () => requestMobilePair("online"));
    }
    const btnPairClear = document.getElementById("btn-mobile-pair-clear");
    if (btnPairClear) {
      btnPairClear.addEventListener("click", () => {
        clearMobilePairView();
        if (pairHint) pairHint.hidden = true;
        showToast("已清除页面配对码与二维码显示", "info");
      });
    }
    const btnCopyPair = document.getElementById("btn-copy-mobile-pair");
    if (btnCopyPair) {
      btnCopyPair.addEventListener("click", async () => {
        const val = pairTokenOut ? pairTokenOut.value : "";
        if (!val) return;
        try {
          await navigator.clipboard.writeText(val);
          showToast("已复制配对令牌", "success");
        } catch {
          showToast("复制失败，请手动全选复制", "warning");
        }
      });
    }

    document.getElementById("admin-settings-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      if (!e.currentTarget.reportValidity()) return;
      const reqInviteBox = document.getElementById("adm-require-invite");
      const rcBox = document.getElementById("adm-remote-control-enabled");
      const payload = {
        max_accounts: Number.parseInt(document.getElementById("adm-max-accounts").value, 10),
        scheduler_paused: document.getElementById("adm-scheduler-paused").checked,
        announcement: document.getElementById("adm-announcement").value.trim(),
      };
      if (rcBox) payload.remote_control_enabled = Boolean(rcBox.checked);
      if (!reqInviteBox.disabled) payload.require_invite_code = reqInviteBox.checked;
      try {
        await apiFetch("/api/admin/settings", {
          method: "PUT",
          body: JSON.stringify(payload),
        });
        await refreshAll();
        showToast("系统设置已保存", "success");
      } catch (err) {
        showToast(err.message, "danger");
      }
    });

    // 签发 20 位加密邀请码（支持批量）
    document.getElementById("create-invite-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      if (!e.currentTarget.reportValidity()) return;
      const payload = {
        plan_type: document.getElementById("inv-plan-type").value,
        duration_days: Number.parseInt(document.getElementById("inv-duration-days").value || "0", 10),
        count: Number.parseInt(document.getElementById("inv-count").value || "1", 10),
        note: document.getElementById("inv-note").value.trim(),
        max_uses: Number.parseInt(document.getElementById("inv-max-uses").value || "1", 10),
      };
      const code = document.getElementById("inv-code").value.trim();
      if (code) {
        payload.code = code;
        payload.count = 1;
      }
      const expDays = document.getElementById("inv-expires-days").value.trim();
      if (expDays) payload.expires_in_days = Number.parseInt(expDays, 10);
      try {
        const created = await apiFetch("/api/admin/invites", {
          method: "POST",
          body: JSON.stringify(payload),
        });
        document.getElementById("inv-code").value = "";
        document.getElementById("inv-note").value = "";
        const items = Array.isArray(created.items) ? created.items : [created];
        const lines = items.map((it) => it.formatted_code || it.code).join("\n");
        document.getElementById("batch-codes-output").value = lines;
        document.getElementById("batch-codes-box").hidden = false;
        await refreshAll();
        showToast(`已签发 ${items.length} 个 20 位加密邀请码`, "success");
      } catch (err) {
        showToast(err.message, "danger");
      }
    });

    document.getElementById("btn-copy-batch-codes").addEventListener("click", async () => {
      const text = document.getElementById("batch-codes-output").value;
      if (!text) return;
      try {
        await navigator.clipboard.writeText(text);
        showToast("已复制全部邀请码到剪贴板", "success");
      } catch {
        showToast("复制失败，请手动全选复制", "warning");
      }
    });

    // 邀请码解密与 Ed25519 验签测试器
    document.getElementById("inspect-invite-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      const code = document.getElementById("inspect-code-input").value.trim();
      const pre = document.getElementById("inspect-result-pre");
      if (!code) return;
      try {
        const res = await apiFetch("/api/admin/invites/inspect", {
          method: "POST",
          body: JSON.stringify({ code }),
        });
        pre.textContent = JSON.stringify(res, null, 2);
        pre.hidden = false;
        showToast(res.signature_valid ? "✓ Ed25519 公钥验签通过" : "已返回解码检查结果", res.signature_valid ? "success" : "warning");
      } catch (err) {
        showToast(err.message, "danger");
      }
    });

    const confirmDialog = document.getElementById("admin-confirm-dialog");
    document.getElementById("btn-adm-cancel").addEventListener("click", () => {
      pendingConfirmAction = null;
      confirmDialog.close();
    });
    document.getElementById("btn-adm-confirm").addEventListener("click", async () => {
      const fn = pendingConfirmAction;
      pendingConfirmAction = null;
      confirmDialog.close();
      if (typeof fn === "function") {
        try {
          await fn();
        } catch (err) {
          showToast(err.message, "danger");
        }
      }
    });
  }

  document.addEventListener("DOMContentLoaded", () => {
    bindEvents();
    syncTabFromHash();
    window.addEventListener("hashchange", syncTabFromHash);
    refreshAll().then(() => syncTabFromHash());
  });
})();
