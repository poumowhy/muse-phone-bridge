import crypto from 'node:crypto';

/**
 * Constant-time token comparison that safely handles missing values and unequal byte lengths.
 */
export function timingSafeTokenEqual(provided: string | undefined, expected: string): boolean {
  if (!provided || !expected) {
    return false;
  }
  const providedBuf = Buffer.from(provided, 'utf8');
  const expectedBuf = Buffer.from(expected, 'utf8');
  if (providedBuf.length !== expectedBuf.length) {
    return false;
  }
  return crypto.timingSafeEqual(providedBuf, expectedBuf);
}

function getHeaderCaseInsensitive(
  headers: Record<string, string | string[] | undefined>,
  targetName: string,
): string | undefined {
  const lowerTarget = targetName.toLowerCase();
  for (const [key, value] of Object.entries(headers)) {
    if (key.toLowerCase() !== lowerTarget || value === undefined) {
      continue;
    }
    const raw = Array.isArray(value) ? value[0] : value;
    const trimmed = raw?.trim();
    if (trimmed) {
      return trimmed;
    }
  }
  return undefined;
}

/**
 * Extracts a token from `Authorization: Bearer <token>` or an optional custom header.
 */
export function extractBearerOrHeaderToken(
  headers: Record<string, string | string[] | undefined>,
  customHeader?: string,
): string | undefined {
  const authHeader = getHeaderCaseInsensitive(headers, 'authorization');
  if (authHeader) {
    const match = /^bearer\s+(.+)$/i.exec(authHeader);
    if (match?.[1]) {
      const token = match[1].trim();
      if (token) {
        return token;
      }
    }
  }

  if (customHeader) {
    const headerName = customHeader.trim();
    if (headerName) {
      return getHeaderCaseInsensitive(headers, headerName);
    }
  }

  return undefined;
}
