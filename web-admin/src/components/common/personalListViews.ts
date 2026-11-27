export interface ListViewState {
  columns: string[];
  sort: string;
  filters: Record<string, string>;
}
