let loadedModule = null;
let pendingPromise = null;
let loadedManifest = null;
let pendingManifestPromise = null;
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

export function getLoadedDemoManifest() {
  return loadedManifest;
}

export async function loadDemoManifest() {
  if (loadedManifest) return loadedManifest;
  pendingManifestPromise ||= import('./demoManifest.js').then(mod => {
    loadedManifest = mod;
    return mod;
  });
  return pendingManifestPromise;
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
