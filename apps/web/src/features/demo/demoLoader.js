let loadedModule = null;
let pendingPromise = null;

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
