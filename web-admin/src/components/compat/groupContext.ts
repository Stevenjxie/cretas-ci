import type { ComputedRef, InjectionKey } from 'vue';
export type OptionValue = string | number | boolean;
export const radioGroup = Symbol('CompatRadioGroup') as InjectionKey<{
  value: ComputedRef<OptionValue | undefined>; disabled: ComputedRef<boolean>; name: ComputedRef<string>; update: (value: OptionValue) => void;
}>;
export const checkboxGroup = Symbol('CompatCheckboxGroup') as InjectionKey<{
  values: ComputedRef<OptionValue[]>; disabled: ComputedRef<boolean>; toggle: (value: OptionValue, checked: boolean) => void;
  atLimit: (checked: boolean) => boolean;
}>;
