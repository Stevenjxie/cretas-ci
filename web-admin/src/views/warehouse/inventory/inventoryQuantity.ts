/** Add two quantities at the six-decimal inventory precision. */
export function addInventoryQuantities(current: number, delta: number): number {
  return Number((current + delta).toFixed(6));
}
