import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import express from 'express';
import { extractBearerOrHeaderToken, timingSafeTokenEqual } from './auth.js';
import { DeviceHub } from './deviceHub.js';
import { createMcpHttpRouter, type CachedScreenshot } from './mcpServer.js';

export interface GatewayConfig {
  port: number;
  host: string;
  mcpAuthToken: string;
  mcpApiKeyHeader?: string;
  deviceAuthToken: string;
  stateless: boolean;
  publicBaseUrl?: string;
  sessionTtlMs?: number;
}

/**
 * Loads gateway configuration strictly from environment variables.
 */
export function loadConfigFromEnv(): GatewayConfig {
  const mcpAuthToken = process.env.MCP_AUTH_TOKEN?.trim();
  if (!mcpAuthToken) {
    throw new Error('Missing required environment variable: MCP_AUTH_TOKEN');
  }

  const deviceAuthToken = process.env.DEVICE_AUTH_TOKEN?.trim();
  if (!deviceAuthToken) {
    throw new Error('Missing required environment variable: DEVICE_AUTH_TOKEN');
  }
  if (timingSafeTokenEqual(mcpAuthToken, deviceAuthToken)) {
    throw new Error('MCP_AUTH_TOKEN and DEVICE_AUTH_TOKEN must be distinct values');
  }

  const rawPort = process.env.PORT?.trim();
  let port = 3000;
  if (rawPort !== undefined && rawPort !== '') {
    if (!/^\d+$/.test(rawPort)) {
      throw new Error(`Invalid PORT environment variable: "${rawPort}"`);
    }
    port = Number.parseInt(rawPort, 10);
    if (port < 0 || port > 65535) {
      throw new Error(`PORT out of valid range (0-65535): ${port}`);
    }
  }

  const host = process.env.HOST?.trim() || '0.0.0.0';
  const mcpApiKeyHeader = process.env.MCP_API_KEY_HEADER?.trim() || undefined;
  const stateless = process.env.MCP_STATELESS?.trim().toLowerCase() === 'true';
  const publicBaseUrl = process.env.PUBLIC_BASE_URL?.trim() || undefined;

  return {
    port,
    host,
    mcpAuthToken,
    mcpApiKeyHeader,
    deviceAuthToken,
    stateless,
    publicBaseUrl,
  };
}

/**
 * Constructs the Express gateway app, authenticated /mcp router, /healthz endpoint, and DeviceHub.
 */
export function createGatewayApp(config: GatewayConfig): {
  app: express.Express;
  hub: DeviceHub;
  close: () => Promise<void>;
} {
  const hub = new DeviceHub({ deviceAuthToken: config.deviceAuthToken });
  const latestScreenshots = new Map<string, CachedScreenshot>();
  const mcpRouter = createMcpHttpRouter({
    hub,
    stateless: config.stateless,
    sessionTtlMs: config.sessionTtlMs,
    latestScreenshots,
  });

  const app = express();
  app.disable('x-powered-by');

  app.get('/healthz', (_req, res) => {
    res.status(200).json({
      ok: true,
      onlineDevices: hub.listDevices().length,
    });
  });

  const mcpAuthMiddleware: express.RequestHandler = (req, res, next) => {
    const token = extractBearerOrHeaderToken(req.headers, config.mcpApiKeyHeader);
    if (!timingSafeTokenEqual(token, config.mcpAuthToken)) {
      res.status(401).json({
        jsonrpc: '2.0',
        error: { code: -32001, message: 'Unauthorized' },
        id: null,
      });
      return;
    }
    next();
  };

  const jsonErrorHandler: express.ErrorRequestHandler = (err, _req, res, next) => {
    if (err instanceof SyntaxError && 'body' in err) {
      res.status(400).json({
        jsonrpc: '2.0',
        error: { code: -32700, message: 'Parse error: Invalid JSON' },
        id: null,
      });
      return;
    }
    next(err);
  };

  app.use('/mcp', mcpAuthMiddleware, express.json({ limit: '4mb' }), jsonErrorHandler, mcpRouter);

  let closePromise: Promise<void> | undefined;
  const close = async (): Promise<void> => {
    if (closePromise) {
      return closePromise;
    }
    closePromise = Promise.allSettled([mcpRouter.close(), hub.close()]).then(() => undefined);
    return closePromise;
  };

  return { app, hub, close };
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
  const config = loadConfigFromEnv();
  const gateway = createGatewayApp(config);
  const server = http.createServer(gateway.app);

  server.on('upgrade', (req, socket, head) => {
    try {
      const pathname = new URL(req.url ?? '/', 'http://localhost').pathname;
      if (pathname === '/ws/device') {
        gateway.hub.handleUpgrade(req, socket, head);
        return;
      }
    } catch {
      // Malformed upgrade URL falls through to socket teardown.
    }
    socket.destroy();
  });

  const shutdown = () => {
    void gateway.close().finally(() => {
      server.close(() => {
        process.exit(0);
      });
    });
  };
  process.once('SIGINT', shutdown);
  process.once('SIGTERM', shutdown);

  server.listen(config.port, config.host, () => {
    const mode = config.stateless ? 'stateless' : 'stateful';
    const base = config.publicBaseUrl ?? `http://${config.host}:${config.port}`;
    console.log(`Muse Phone Bridge gateway listening on ${config.host}:${config.port} (${mode})`);
    console.log(`MCP endpoint: ${base.replace(/\/$/, '')}/mcp`);
  });
}
