/** Older responses can carry a formatted ID in a display-name field. */
export function userDisplayName(value: unknown): string {
  const name = typeof value === 'string' ? value.trim() : '';
  return name && !/^(?:用户\s*)?#?\s*\d+$/.test(name) ? name : '未知用户';
}
