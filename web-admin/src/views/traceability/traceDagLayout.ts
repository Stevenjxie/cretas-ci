import {
  DAG_COL_GAP, DAG_FIT_PADDING, DAG_MIN_ZOOM, DAG_NODE_H, DAG_NODE_W, DAG_ROW_GAP,
  type TraceGraphNode,
} from './traceGraph';

interface CardSize {
  width: number;
  height: number;
}

interface Card extends CardSize {
  id: string;
  kind: TraceGraphNode['kind'];
}

interface Column extends CardSize {
  cards: Card[];
  center: number;
}

interface Row extends CardSize {
  columns: Column[];
}

export function layoutTraceDag(
  nodes: TraceGraphNode[],
  sizes: ReadonlyMap<string, CardSize>,
  viewportWidth: number,
) {
  const grouped = new Map<number, Card[]>();
  for (const { id, column, kind } of nodes) {
    const cards = grouped.get(column) ?? [];
    const size = sizes.get(id);
    cards.push({ id, kind, width: size?.width || DAG_NODE_W, height: size?.height || DAG_NODE_H });
    grouped.set(column, cards);
  }

  const singleShipment = nodes.filter(node => node.kind === 'shipment').length === 1;
  const columns = [...grouped.entries()].sort(([a], [b]) => a - b).map(([, cards]) => {
    const height = cards.reduce((sum, card) => sum + card.height, (cards.length - 1) * DAG_ROW_GAP);
    const isPost = cards[0].kind === 'quality' || cards[0].kind === 'downstream';
    // Keep an open lane through the inspection column for the batch-to-shipment edge.
    const center = singleShipment && isPost
      ? cards.slice(0, Math.ceil(cards.length / 2)).reduce((sum, card) => sum + card.height + DAG_ROW_GAP, -DAG_ROW_GAP / 2)
      : height / 2;
    return {
      cards, width: Math.max(...cards.map(card => card.width)),
      height: 2 * Math.max(center, height - center), center,
    };
  });
  const rowLimit = viewportWidth > 0 ? (viewportWidth - 2 * DAG_FIT_PADDING) / DAG_MIN_ZOOM : Infinity;
  const rows: Row[] = [];
  let row: Row = { columns: [], width: 0, height: 0 };
  for (const column of columns) {
    if (row.columns.length && row.width + DAG_COL_GAP + column.width > rowLimit) {
      rows.push(row);
      row = { columns: [], width: 0, height: 0 };
    }
    row.width += (row.columns.length ? DAG_COL_GAP : 0) + column.width;
    row.height = Math.max(row.height, column.height);
    row.columns.push(column);
  }
  if (row.columns.length) rows.push(row);

  const width = Math.max(0, ...rows.map(row => row.width));
  const positions = new Map<string, { x: number; y: number; row: number; reversed: boolean }>();
  let top = 0;
  rows.forEach((row, index) => {
    const reversed = index % 2 === 1;
    // Align each turn so the chain continues at the same side of the canvas.
    let x = reversed ? width : 0;
    for (const column of row.columns) {
      if (reversed) x -= column.width;
      let y = top + row.height / 2 - column.center;
      for (const card of column.cards) {
        positions.set(card.id, { x, y, row: index, reversed });
        y += card.height + DAG_ROW_GAP;
      }
      x += reversed ? -DAG_COL_GAP : column.width + DAG_COL_GAP;
    }
    top += row.height + 2 * DAG_ROW_GAP;
  });
  return { positions, width, height: Math.max(0, top - 2 * DAG_ROW_GAP) };
}
