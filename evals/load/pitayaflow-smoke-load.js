import http from 'k6/http'
import {check, group, sleep} from 'k6'
import {Rate, Trend} from 'k6/metrics'

const baseUrl = (__ENV.PF_BASE_URL || 'http://127.0.0.1:18080').replace(/\/$/, '')
const vus = Number(__ENV.PF_VUS || 4)
const duration = __ENV.PF_DURATION || '30s'
export const options = {
  vus,
  duration,
  thresholds: {
    http_req_failed: ['rate<0.02'],
    http_req_duration: ['p(95)<1500'],
    pf_errors: ['rate<0.02'],
  },
}

const errors = new Rate('pf_errors')
const apiLatency = new Trend('pf_api_latency', true)

function jsonParams(token, expectedStatuses) {
  const headers = {'Content-Type': 'application/json'}
  if (token) headers.Authorization = `Bearer ${token}`
  const params = {headers}
  if (expectedStatuses) params.responseCallback = http.expectedStatuses(...expectedStatuses)
  return params
}

function request(method, path, body, token, expectedStatuses) {
  const started = Date.now()
  const response = http.request(method, `${baseUrl}${path}`, body ? JSON.stringify(body) : null, jsonParams(token, expectedStatuses))
  apiLatency.add(Date.now() - started)
  return response
}

function ok(response, expected, name) {
  const passed = check(response, {[`${name} status`]: value => value.status === expected})
  errors.add(!passed)
  return passed
}

export default function () {
  let token = null
  group('health and multi-user auth', () => {
    const health = http.get(`${baseUrl}/actuator/health`)
    ok(health, 200, 'health')

    const config = request('GET', '/api/v1/auth/config', null)
    ok(config, 200, 'auth config')

    const suffix = `${__VU}_${__ITER}_${Date.now() % 100000}`
    const username = `k6_${suffix}`
    const password = __ENV.PF_K6_PASSWORD || 'k6-fixture-password-123'

    const registration = request('POST', '/api/v1/auth/register', {username, password, display_name: `K6 ${__VU}`})
    ok(registration, 201, 'register')

    const login = request('POST', '/api/v1/login', {username, password})
    const loggedIn = ok(login, 200, 'login')
    token = loggedIn ? login.json('token') : null

    const me = request('GET', '/api/v1/auth/me', null, token)
    ok(me, 200, 'auth me')

    const otherMe = request('GET', '/api/v1/auth/me', null, 'invalid-k6-token', [401])
    ok(otherMe, 401, 'invalid token rejected')
  })

  group('public community read path', () => {
    const channels = request('GET', '/api/v1/community/channels', null)
    ok(channels, 200, 'community channels')

    const feed = request('GET', '/api/v1/community/feed?limit=10', null)
    ok(feed, 200, 'community feed')
  })

  group('private isolation and logout revocation', () => {
    const privateResource = request('GET', `/api/v1/media/private-k6-${__VU}`, null, 'invalid-k6-token', [401, 404])
    const isolated = privateResource.status === 401 || privateResource.status === 404
    const passed = check(privateResource, {'private resource isolated': () => isolated})
    errors.add(!passed)

    if (token) {
      const logout = request('POST', '/api/v1/auth/logout', null, token)
      ok(logout, 200, 'logout')
      const revoked = request('GET', '/api/v1/auth/me', null, token, [401])
      ok(revoked, 401, 'revoked token rejected')
    }
  })

  sleep(0.25)
}
