import { defineComponent, type PropType, type VNode } from 'vue';

export const CompatTabPane = defineComponent({ name: 'CompatTabPane', setup: () => (): null => null });
export const CompatCollapseItem = defineComponent({ name: 'CompatCollapseItem', setup: () => (): null => null });
export const CompatStep = defineComponent({ name: 'CompatStep', setup: () => (): null => null });
export const CompatDropdownMenu = defineComponent({ name: 'CompatDropdownMenu', setup: () => (): null => null });
export const CompatDropdownItem = defineComponent({ name: 'CompatDropdownItem', setup: () => (): null => null });
export const CompatOptionGroup = defineComponent({ name: 'CompatOptionGroup', setup: () => (): null => null });
export const CompatSlot = defineComponent({
  props: { node: { type: Object as PropType<VNode>, required: true }, name: { type: String, default: 'default' } },
  setup(props) {
    return () => {
      const children = props.node.children;
      if (children && typeof children === 'object' && !Array.isArray(children)) {
        const slot = children[props.name];
        return typeof slot === 'function' ? slot() : null;
      }
      return props.name === 'default' ? children : null;
    };
  },
});

export const CompatTimelineItem = defineComponent({ name: 'CompatTimelineItem', setup: () => (): null => null });
