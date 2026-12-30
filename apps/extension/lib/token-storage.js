export const EXTENSION_STATE_KEY = 'pf_extension_state_v1';

function hasChromeStorageArea(chromeApi, areaName) {
  const area = chromeApi?.storage?.[areaName];
  return Boolean(area?.get && area?.set && area?.remove);
}

function readWebStorage(storage, key) {
  if (!storage?.getItem) return {};
  try {
    const value = storage.getItem(key);
    const parsed = value ? JSON.parse(value) : {};
    return parsed && typeof parsed === 'object' ? parsed : {};
  } catch {
    return {};
  }
}

function writeWebStorage(storage, key, value) {
  if (!storage?.setItem) return;
  try {
    storage.setItem(key, JSON.stringify(value));
  } catch {
    // Storage can be unavailable in restricted extension contexts.
  }
}

async function readArea(areaName, {chromeApi, localStore, sessionStore}) {
  if (hasChromeStorageArea(chromeApi, areaName)) {
    const data = await chromeApi.storage[areaName].get(EXTENSION_STATE_KEY);
    const value = data?.[EXTENSION_STATE_KEY];
    return value && typeof value === 'object' ? value : {};
  }
  return readWebStorage(areaName === 'local' ? localStore : sessionStore, EXTENSION_STATE_KEY);
}

async function writeArea(areaName, value, {chromeApi, localStore, sessionStore}) {
  if (hasChromeStorageArea(chromeApi, areaName)) {
    await chromeApi.storage[areaName].set({[EXTENSION_STATE_KEY]: value});
    return;
  }
  writeWebStorage(areaName === 'local' ? localStore : sessionStore, EXTENSION_STATE_KEY, value);
}

async function removeArea(areaName, {chromeApi, localStore, sessionStore}) {
  if (hasChromeStorageArea(chromeApi, areaName)) {
    await chromeApi.storage[areaName].remove(EXTENSION_STATE_KEY);
    return;
  }
  const storage = areaName === 'local' ? localStore : sessionStore;
  try {
    storage?.removeItem?.(EXTENSION_STATE_KEY);
  } catch {
    // Storage can be unavailable in restricted extension contexts.
  }
}

function storageOptions(options = {}) {
  return {
    chromeApi: options.chromeApi ?? globalThis.chrome,
    localStore: options.localStore ?? globalThis.localStorage,
    sessionStore: options.sessionStore ?? globalThis.sessionStorage,
  };
}

export async function loadExtensionState(options = {}) {
  const stores = storageOptions(options);
  const session = await readArea('session', stores);
  const persistent = await readArea('local', stores);
  const rememberToken = persistent.rememberToken === true;
  const sessionToken = typeof session.token === 'string' ? session.token : '';
  const persistedToken = rememberToken && typeof persistent.token === 'string' ? persistent.token : '';

  if (!rememberToken && persistent.token) {
    const migrated = {...persistent};
    delete migrated.token;
    migrated.rememberToken = false;
    await writeArea('local', migrated, stores);
  }

  return {
    ...persistent,
    rememberToken,
    token: sessionToken || persistedToken,
  };
}

export async function saveExtensionState(state, options = {}) {
  const stores = storageOptions(options);
  const rememberToken = state?.rememberToken === true;
  const persistent = {
    serverOrigin: state?.serverOrigin,
    username: state?.username,
    userId: state?.userId,
    theme: state?.theme,
    rememberToken,
  };
  if (rememberToken && typeof state?.token === 'string' && state.token) {
    persistent.token = state.token;
  }
  await writeArea('local', persistent, stores);

  if (rememberToken || typeof state?.token !== 'string' || !state.token) {
    await removeArea('session', stores);
  } else {
    await writeArea('session', {token: state.token}, stores);
  }
}

export async function clearExtensionTokens(options = {}) {
  const stores = storageOptions(options);
  const persistent = await readArea('local', stores);
  const migrated = {...persistent};
  delete migrated.token;
  await writeArea('local', migrated, stores);
  await removeArea('session', stores);
}
