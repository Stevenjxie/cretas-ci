import { onActivated, onDeactivated, onMounted } from 'vue';

/** Refresh a cached list on return. The initial activation shares the mount read. */
export function useWorkspaceListRefresh(load: () => Promise<unknown>) {
  let active = true;
  let running = false;
  let pending = false;

  async function refresh() {
    pending = true;
    if (running) return;
    running = true;
    try {
      while (active && pending) {
        pending = false;
        await load();
      }
    } finally {
      running = false;
    }
  }

  onMounted(refresh);
  onDeactivated(() => { active = false; });
  onActivated(() => {
    if (active) return;
    active = true;
    return refresh();
  });
}
