export function elementColor(value?: string, fallback: 'neutral' | 'primary' | 'info' = 'neutral') {
  switch (value) {
    case 'danger': case 'error': return 'error';
    case 'primary': case 'success': case 'warning': case 'info': return value;
    default: return fallback;
  }
}

export function elementSize(size?: string) {
  return size === 'small' ? 'sm' : size === 'large' ? 'lg' : 'md';
}

export function floatingPosition(placement?: string) {
  const [side, align] = placement?.split('-') ?? [];
  return {
    side: side === 'left' || side === 'right' || side === 'bottom' ? side : 'top' as const,
    align: align === 'start' || align === 'end' ? align : 'center' as const,
  };
}
