let loadedModule = null;
let pendingPromise = null;
let loadedSyntheticMediaEngine = null;
let pendingSyntheticMediaEngine = null;

export function registerDemoModule(mod) {
  loadedModule = mod;
}

export function getLoadedDemoModule() {
  return loadedModule;
}

export async function loadDemoModule() {
  if (loadedModule) return loadedModule;
  pendingPromise ||= import('./demoData.js').then(mod => {
    loadedModule = mod;
    return mod;
  });
  return pendingPromise;
}

export function getLoadedSyntheticMediaEngine() {
  return loadedSyntheticMediaEngine;
}

export async function loadSyntheticMediaEngine() {
  if (loadedSyntheticMediaEngine) return loadedSyntheticMediaEngine;
  pendingSyntheticMediaEngine ||= import('./syntheticMediaEngine.js').then(mod => {
    loadedSyntheticMediaEngine = mod;
    return mod;
  });
  return pendingSyntheticMediaEngine;
}
