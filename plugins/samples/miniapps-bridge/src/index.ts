import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process';
import http from 'node:http';
import { definePlugin, log, type PluginHandler } from '@jieapi/plugin-sdk';

const BINARY_NAME = 'miniapps-farm';
const HOST = '127.0.0.1';
const PORT = 20129;
const BASE_URL = `http://${HOST}:${PORT}`;
const PROVIDER_BASE_URL = `${BASE_URL}/v1`;
const PROVIDER_ID = 'miniapps';
const MAX_BODY_BYTES = 64 * 1024;
const MAX_LOG_LINES = 200;
const START_TIMEOUT_MS = 6_000;
const STOP_TIMEOUT_MS = 2_000;

interface HttpResult {
  statusCode: number;
  body: string;
}

interface HealthSnapshot extends HttpResult {
  healthy: boolean;
}

interface ChildSnapshot {
  pid: number | null;
  alive: boolean;
  exitCode: number | null;
  signalCode: string | null;
}

interface CreditsSnapshot extends HttpResult {
  available: boolean;
}

interface BridgeStatus {
  providerId: string;
  providerBaseUrl: string;
  healthUrl: string;
  binary: string;
  running: boolean;
  healthy: boolean;
  startError: string | null;
  child: ChildSnapshot | null;
  health: HealthSnapshot;
  credits: CreditsSnapshot;
  logs: string[];
  instructions: string[];
}

let bridge: ChildProcessWithoutNullStreams | null = null;
let starting = false;
let startError: string | null = null;
const logs: string[] = [];

function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

function appendLog(line: string): void {
  logs.push(line);
  while (logs.length > MAX_LOG_LINES) logs.shift();
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function request(pathname: string, timeoutMs: number): Promise<HttpResult> {
  return new Promise((resolve, reject) => {
    const requestUrl = `${BASE_URL}${pathname}`;
    const requestHandle = http.get(requestUrl, { timeout: timeoutMs }, (response) => {
      let body = '';
      response.setEncoding('utf8');
      response.on('data', (chunk: string) => {
        body += chunk;
        if (body.length > MAX_BODY_BYTES) {
          response.destroy();
          reject(new Error(`响应超过 ${MAX_BODY_BYTES} 字节限制: ${pathname}`));
        }
      });
      response.on('end', () => {
        resolve({ statusCode: response.statusCode ?? 0, body });
      });
    });
    requestHandle.on('timeout', () => {
      requestHandle.destroy(new Error(`请求超时: ${pathname}`));
    });
    requestHandle.on('error', reject);
  });
}

async function probeHealth(): Promise<HealthSnapshot> {
  try {
    const result = await request('/healthz', 2_000);
    return { ...result, healthy: result.statusCode >= 200 && result.statusCode < 300 };
  } catch (error) {
    return { statusCode: 0, body: errorMessage(error), healthy: false };
  }
}

async function probeCredits(): Promise<CreditsSnapshot> {
  try {
    const result = await request('/v1/credits', 2_000);
    return { ...result, available: result.statusCode >= 200 && result.statusCode < 300 };
  } catch (error) {
    return { statusCode: 0, body: errorMessage(error), available: false };
  }
}

function describeChild(): ChildSnapshot | null {
  if (!bridge) return null;
  return {
    pid: bridge.pid,
    alive: !bridge.killed && bridge.exitCode === null,
    exitCode: bridge.exitCode,
    signalCode: bridge.signalCode
  };
}

async function collectStatus(): Promise<BridgeStatus> {
  const health = await probeHealth();
  const credits = await probeCredits();
  return {
    providerId: PROVIDER_ID,
    providerBaseUrl: PROVIDER_BASE_URL,
    healthUrl: `${BASE_URL}/healthz`,
    binary: BINARY_NAME,
    running: bridge !== null,
    healthy: health.healthy,
    startError,
    child: describeChild(),
    health,
    credits,
    logs: [...logs.slice(-MAX_LOG_LINES)],
    instructions: [
      `miniapps-farm login --email 你的邮箱 --manual`,
      `miniapps-farm serve --addr ${HOST}:${PORT}`
    ]
  };
}

function cleanupBridge(target: ChildProcessWithoutNullStreams): void {
  if (bridge === target) bridge = null;
}

function attachBridgeHandlers(target: ChildProcessWithoutNullStreams): void {
  target.stdout.on('data', (chunk: Buffer) => {
    appendLog(chunk.toString('utf8').trimEnd());
  });
  target.stderr.on('data', (chunk: Buffer) => {
    appendLog(chunk.toString('utf8').trimEnd());
  });
  target.on('error', (error) => {
    startError = errorMessage(error);
    appendLog(`bridge error: ${startError}`);
    cleanupBridge(target);
  });
  target.on('exit', (code, signal) => {
    appendLog(`bridge exited: code=${code ?? 'null'} signal=${signal ?? 'null'}`);
    cleanupBridge(target);
  });
}

async function waitUntilHealthy(): Promise<HealthSnapshot> {
  const deadline = Date.now() + START_TIMEOUT_MS;
  while (Date.now() < deadline) {
    const snapshot = await probeHealth();
    if (snapshot.healthy) return snapshot;
    await sleep(250);
  }
  return probeHealth();
}

async function startBridge(): Promise<BridgeStatus> {
  if (bridge && !bridge.killed) {
    return collectStatus();
  }

  const existingHealth = await probeHealth();
  if (existingHealth.healthy) {
    appendLog('detected an already-running bridge without a managed child process');
    return collectStatus();
  }

  if (starting) {
    return collectStatus();
  }

  starting = true;
  startError = null;
  try {
    const target = spawn(BINARY_NAME, ['serve', `--addr=${HOST}:${PORT}`], {
      stdio: ['ignore', 'pipe', 'pipe']
    });
    bridge = target;
    attachBridgeHandlers(target);
    await waitUntilHealthy();
    return collectStatus();
  } catch (error) {
    startError = errorMessage(error);
    appendLog(`start failed: ${startError}`);
    return collectStatus();
  } finally {
    starting = false;
  }
}

async function stopBridge(): Promise<BridgeStatus> {
  const target = bridge;
  if (!target) {
    return collectStatus();
  }

  bridge = null;
  const exited = new Promise<boolean>((resolve) => {
    target.once('exit', () => resolve(true));
    setTimeout(() => resolve(false), STOP_TIMEOUT_MS);
  });
  target.kill('SIGTERM');
  const graceful = await exited;
  if (!graceful) target.kill('SIGKILL');
  await sleep(100);
  return collectStatus();
}

process.on('exit', () => {
  if (bridge && !bridge.killed) bridge.kill('SIGTERM');
});

process.on('unhandledRejection', (error: unknown) => {
  log(`miniapps-bridge unhandled rejection: ${errorMessage(error)}`);
});

const handlers = {
  'bridge.started': async (): Promise<BridgeStatus> => {
    try {
      return await startBridge();
    } catch (error) {
      log(`miniapps-bridge autostart failed: ${errorMessage(error)}`);
      return collectStatus();
    }
  },
  'bridge.status': async (): Promise<BridgeStatus> => collectStatus(),
  'bridge.start': async (): Promise<BridgeStatus> => startBridge(),
  'bridge.stop': async (): Promise<BridgeStatus> => stopBridge()
} satisfies Record<string, PluginHandler>;

definePlugin({ handlers });
