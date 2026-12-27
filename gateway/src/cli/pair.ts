import crypto from 'node:crypto';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

export interface PairingBundleOptions {
  publicBaseUrl: string;
  deviceAuthToken: string;
  mcpAuthToken: string;
  deviceId?: string;
}

export interface PairingBundle {
  androidAppConfig: {
    wsUrl: string;
    deviceId: string;
    deviceToken: string;
  };
  museConnector: {
    transport: 'streamable_http';
    url: string;
    bearerToken: string;
  };
}

/**
 * Builds Android companion app WebSocket config and Meta Muse Custom Connector config
 * from a public HTTP/HTTPS gateway base URL and isolated auth tokens.
 */
export function buildPairingBundle(options: PairingBundleOptions): PairingBundle {
  const rawBaseUrl = options.publicBaseUrl?.trim();
  if (!rawBaseUrl) {
    throw new Error('publicBaseUrl is required');
  }

  const deviceAuthToken = options.deviceAuthToken?.trim();
  if (!deviceAuthToken) {
    throw new Error('deviceAuthToken is required');
  }

  const mcpAuthToken = options.mcpAuthToken?.trim();
  if (!mcpAuthToken) {
    throw new Error('mcpAuthToken is required');
  }

  let parsed: URL;
  try {
    parsed = new URL(rawBaseUrl);
  } catch {
    throw new Error(`Invalid publicBaseUrl: "${rawBaseUrl}"`);
  }

  if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') {
    throw new Error(`publicBaseUrl must use http:// or https:// (got "${parsed.protocol}")`);
  }

  const basePath = parsed.pathname.replace(/\/+$/, '');
  const httpBase = `${parsed.protocol}//${parsed.host}${basePath}`;
  const wsProtocol = parsed.protocol === 'https:' ? 'wss:' : 'ws:';
  const wsUrl = `${wsProtocol}//${parsed.host}${basePath}/ws/device`;
  const mcpUrl = `${httpBase}/mcp`;
  const deviceId = options.deviceId?.trim() || crypto.randomUUID();

  return {
    androidAppConfig: {
      wsUrl,
      deviceId,
      deviceToken: deviceAuthToken,
    },
    museConnector: {
      transport: 'streamable_http',
      url: mcpUrl,
      bearerToken: mcpAuthToken,
    },
  };
}

function maskSecret(secret: string): string {
  if (secret.length <= 8) {
    return '*'.repeat(secret.length);
  }
  return `${secret.slice(0, 4)}...${secret.slice(-4)}`;
}

function printUsage(): void {
  console.log(`Usage: npm run pair -- [options]

Options:
  --url <base-url>            Public HTTP/HTTPS gateway URL (env: PUBLIC_BASE_URL)
  --device-token <token>      Android device WebSocket token (env: DEVICE_AUTH_TOKEN)
  --mcp-token <token>         Meta Muse MCP bearer token (env: MCP_AUTH_TOKEN)
  --device-id <id>            Optional device ID (defaults to random UUID)
  --json                      Print complete pairing bundle as raw JSON
  -h, --help                  Show this help message`);
}

function runCli(argv: string[]): number {
  const { values } = parseArgs({
    args: argv,
    options: {
      url: { type: 'string' },
      'device-token': { type: 'string' },
      'mcp-token': { type: 'string' },
      'device-id': { type: 'string' },
      json: { type: 'boolean', default: false },
      help: { type: 'boolean', short: 'h', default: false },
    },
    strict: true,
    allowPositionals: false,
  });

  if (values.help) {
    printUsage();
    return 0;
  }

  const publicBaseUrl = values.url ?? process.env.PUBLIC_BASE_URL ?? '';
  const deviceAuthToken = values['device-token'] ?? process.env.DEVICE_AUTH_TOKEN ?? '';
  const mcpAuthToken = values['mcp-token'] ?? process.env.MCP_AUTH_TOKEN ?? '';
  const deviceId = values['device-id'];

  const missing: string[] = [];
  if (!publicBaseUrl.trim()) missing.push('--url (or PUBLIC_BASE_URL)');
  if (!deviceAuthToken.trim()) missing.push('--device-token (or DEVICE_AUTH_TOKEN)');
  if (!mcpAuthToken.trim()) missing.push('--mcp-token (or MCP_AUTH_TOKEN)');

  if (missing.length > 0) {
    console.error(`Missing required pairing parameters: ${missing.join(', ')}`);
    printUsage();
    return 1;
  }

  const bundle = buildPairingBundle({
    publicBaseUrl,
    deviceAuthToken,
    mcpAuthToken,
    deviceId,
  });

  if (values.json) {
    console.log(JSON.stringify(bundle, null, 2));
    return 0;
  }

  console.log('=== MuseBridge Android App Config (Paste into App Import Dialog) ===');
  console.log(JSON.stringify(bundle.androidAppConfig, null, 2));
  console.log('');
  console.log('=== Meta Muse Custom Connector Setup ===');
  console.log(`Transport : ${bundle.museConnector.transport}`);
  console.log(`URL       : ${bundle.museConnector.url}`);
  console.log(`Token     : ${maskSecret(bundle.museConnector.bearerToken)} (masked; pass --json or check MCP_AUTH_TOKEN)`);
  console.log('');
  console.log('Security Notice:');
  console.log('- Enter your MCP Bearer Token ONLY inside Meta Muse\'s Secure Credentials prompt.');
  console.log('- NEVER paste deviceToken or bearerToken into chat messages, prompts, or public logs.');

  return 0;
}

function isMainModule(): boolean {
  const entry = process.argv[1];
  if (!entry) {
    return false;
  }
  const resolvedEntry = path.resolve(entry);
  const resolvedSelf = fileURLToPath(import.meta.url);
  if (process.platform === 'win32') {
    return resolvedEntry.toLowerCase() === resolvedSelf.toLowerCase();
  }
  return resolvedEntry === resolvedSelf;
}

if (isMainModule()) {
  try {
    process.exitCode = runCli(process.argv.slice(2));
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    console.error(`Pairing failed: ${message}`);
    process.exitCode = 1;
  }
}
