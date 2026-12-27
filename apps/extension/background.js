/*
 * PitayaFlow Chrome MV3 后台服务脚本：
 * - 管理 Side Panel 的按需开启；
 * - 路由侧边栏消息：仅在用户主动操作时读取当前活跃标签页视频 URL，或通过 chrome.tabs.update 回跳指定秒数。
 */
import { buildTimestampUrl, parseVideoUrl } from './lib/url-parser.js';

function configureSidePanelBehavior() {
  if (chrome?.sidePanel?.setPanelBehavior) {
    chrome.sidePanel.setPanelBehavior({ openPanelOnActionClick: true }).catch(() => {
      // 某些 Chromium 版本需在 action.onClicked 兜底打开，静默交由下方监听器处理
    });
  }
}

if (chrome?.runtime?.onInstalled) {
  chrome.runtime.onInstalled.addListener(() => {
    configureSidePanelBehavior();
  });
}

if (chrome?.runtime?.onStartup) {
  chrome.runtime.onStartup.addListener(() => {
    configureSidePanelBehavior();
  });
}

if (chrome?.action?.onClicked) {
  chrome.action.onClicked.addListener(async tab => {
    if (chrome?.sidePanel?.open && tab?.windowId !== undefined) {
      try {
        await chrome.sidePanel.open({ windowId: tab.windowId });
      } catch {
        // 已通过 openPanelOnActionClick 打开时忽略重复触发
      }
    }
  });
}

async function queryActiveTab() {
  const tabs = await chrome.tabs.query({ active: true, currentWindow: true });
  const tab = Array.isArray(tabs) ? tabs[0] : null;
  if (!tab || !tab.url) {
    return {
      ok: false,
      code: 'NO_ACTIVE_TAB',
      reason: '未检测到可读取的当前标签页，请先切到视频播放页后重试',
    };
  }
  const parsed = parseVideoUrl(tab.url);
  return {
    ok: parsed.ok,
    tabId: tab.id ?? null,
    title: typeof tab.title === 'string' ? tab.title.trim() : '',
    url: tab.url,
    parsed,
    code: parsed.ok ? 'OK' : parsed.code,
    reason: parsed.ok ? '' : parsed.reason,
  };
}

async function seekVideoTab(payload) {
  const rawUrl = payload?.url;
  const seconds = payload?.seconds;
  let targetUrl;
  try {
    targetUrl = buildTimestampUrl(rawUrl, seconds);
  } catch (err) {
    return { ok: false, code: err?.code || 'INVALID_SEEK', reason: err?.message || '无法构造回跳时间戳链接' };
  }

  let targetTabId = typeof payload?.tabId === 'number' ? payload.tabId : null;
  if (targetTabId === null) {
    const tabs = await chrome.tabs.query({ active: true, currentWindow: true });
    targetTabId = tabs?.[0]?.id ?? null;
  }

  if (targetTabId === null) {
    const created = await chrome.tabs.create({ url: targetUrl, active: true });
    return { ok: true, tabId: created?.id ?? null, targetUrl };
  }

  try {
    await chrome.tabs.update(targetTabId, { url: targetUrl, active: true });
    return { ok: true, tabId: targetTabId, targetUrl };
  } catch {
    // 原标签页可能已关闭，兜底新开标签页跳转
    const created = await chrome.tabs.create({ url: targetUrl, active: true });
    return { ok: true, tabId: created?.id ?? null, targetUrl };
  }
}

if (chrome?.tabs?.onActivated) {
  chrome.tabs.onActivated.addListener(info => {
    chrome.runtime.sendMessage({ type: 'PF_TAB_CHANGED', tabId: info?.tabId ?? null }).catch(() => {});
  });
}

if (chrome?.tabs?.onUpdated) {
  chrome.tabs.onUpdated.addListener((tabId, changeInfo) => {
    if (changeInfo?.status === 'complete' || changeInfo?.url) {
      chrome.runtime.sendMessage({ type: 'PF_TAB_CHANGED', tabId, url: changeInfo.url || '' }).catch(() => {});
    }
  });
}

if (chrome?.commands?.onCommand) {
  chrome.commands.onCommand.addListener(async command => {
    if (command !== 'capture-timestamp-note') return;
    try {
      const tabs = await chrome.tabs.query({ active: true, currentWindow: true });
      const active = Array.isArray(tabs) ? tabs[0] : null;
      if (chrome?.sidePanel?.open && active?.windowId !== undefined) {
        await chrome.sidePanel.open({ windowId: active.windowId }).catch(() => {});
      }
      chrome.runtime.sendMessage({ type: 'PF_SHORTCUT_CAPTURE', tabId: active?.id ?? null }).catch(() => {});
    } catch {
      // ignore shortcut errors on restricted pages
    }
  });
}

if (chrome?.runtime?.onMessage) {
  chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
    const type = message?.type;
    if (type === 'PF_GET_ACTIVE_TAB') {
      queryActiveTab()
        .then(result => sendResponse(result))
        .catch(err => sendResponse({ ok: false, code: 'TAB_READ_FAILED', reason: String(err?.message || err) }));
      return true;
    }
    if (type === 'PF_SEEK_TAB') {
      seekVideoTab(message?.payload)
        .then(result => sendResponse(result))
        .catch(err => sendResponse({ ok: false, code: 'TAB_SEEK_FAILED', reason: String(err?.message || err) }));
      return true;
    }
    if (type === 'PF_OPEN_SIDEPANEL') {
      const windowId = message?.payload?.windowId;
      if (chrome?.sidePanel?.open && typeof windowId === 'number') {
        chrome.sidePanel.open({ windowId })
          .then(() => sendResponse({ ok: true }))
          .catch(err => sendResponse({ ok: false, reason: String(err?.message || err) }));
        return true;
      }
      sendResponse({ ok: false, reason: 'sidePanel API 不可用' });
      return false;
    }
    return false;
  });
}
