const forbidden = new Set(['__proto__', 'prototype', 'constructor']);

export function expandCatalogs(catalogs) {
  const messages = {};
  for (const [source, raw] of Object.entries(catalogs)) {
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed) ||
        Object.values(parsed).some(value => typeof value !== 'string')) {
      throw new Error(`${source}: expected a flat object of message strings`);
    }
    // Scan whole JSON string tokens. JSON.parse alone silently keeps the last duplicate.
    for (const [, token, colon] of raw.matchAll(/("(?:\\.|[^"\\])*")\s*(:)?/gs)) {
      if (!colon) continue;
      const key = JSON.parse(token);
      const parts = key.split('.');
      if (parts.some(part => !part.trim() || forbidden.has(part))) {
        throw new Error(`${source}: invalid locale key ${key}`);
      }
      const leaf = parts.pop();
      let branch = messages;
      for (const part of parts) {
        if (!Object.hasOwn(branch, part)) branch[part] = {};
        if (typeof branch[part] === 'string') throw new Error(`${source}: locale key prefix conflict at ${key}`);
        branch = branch[part];
      }
      if (Object.hasOwn(branch, leaf)) {
        const reason = typeof branch[leaf] === 'string' ? 'duplicate locale key' : 'locale key prefix conflict';
        throw new Error(`${source}: ${reason} at ${key}`);
      }
      branch[leaf] = parsed[key];
    }
  }
  return messages;
}
