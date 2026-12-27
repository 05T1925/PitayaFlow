import {HttpError, httpError} from './http-error.js';

let unauthorizedHandler = null;
export {HttpError};
export function onUnauthorized(handler) { unauthorizedHandler = typeof handler === 'function' ? handler : null; return () => { unauthorizedHandler = null; }; }
export function notifyUnauthorized() { unauthorizedHandler?.(); }
export async function apiRequest(path, {token = '', method = 'GET', body, headers = {}, signal} = {}) {
  const requestHeaders = new Headers(headers);
  if (token) requestHeaders.set('Authorization', `Bearer ${token}`);
  let payload = body;
  if (body !== undefined && body !== null && !(body instanceof FormData) && !(body instanceof Blob) && !(body instanceof Uint8Array) && !(body instanceof ArrayBuffer)) {
    if (!requestHeaders.has('Content-Type')) requestHeaders.set('Content-Type', 'application/json');
    payload = typeof body === 'string' ? body : JSON.stringify(body);
  }
  const response = await fetch(`/api/v1${path}`, {method, headers: requestHeaders, body: payload, signal, cache: 'no-store'});
  if (response.status === 401) { unauthorizedHandler?.(); }
  if (!response.ok) throw await httpError(response);
  return response;
}
export async function apiJson(path, options = {}) { const response = await apiRequest(path, options); return response.status === 204 ? null : response.json(); }
