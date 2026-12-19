import React from 'react';
import { Dimensions, StyleSheet, type ViewProps } from 'react-native';
import { act, fireEvent, render, screen, within } from '@testing-library/react-native';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import processing from '../../i18n/locales/it-IT/processing.json';
import ProductionPlanManagementScreen from '../../screens/processing/ProductionPlanManagementScreen';
import { productionPlanApiClient } from '../../services/api/productionPlanApiClient';

jest.mock('../../store/authStore', () => ({ useAuthStore: () => ({ user: null }) }));
jest.mock('../../services/api/productionPlanApiClient', () => ({
  productionPlanApiClient: {
    getProductionPlans: jest.fn().mockResolvedValue({ success: true, data: { content: [] } }),
  },
}));
jest.mock('../../services/api/productTypeApiClient', () => ({}));
jest.mock('../../services/api/customerApiClient', () => ({}));
jest.mock('../../services/api/conversionApiClient', () => ({}));
jest.mock('../../components/common/ProductTypeSelector', () => ({ ProductTypeSelector: () => null }));
jest.mock('../../components/common/CustomerSelector', () => ({ CustomerSelector: () => null }));
jest.mock('../../components/common/MaterialBatchSelector', () => ({ MaterialBatchSelector: () => null }));
jest.mock('@react-native-community/datetimepicker', () => () => null);
jest.mock('@react-native-picker/picker', () => ({ Picker: Object.assign(() => null, { Item: () => null }) }));
jest.mock('expo-document-picker', () => ({}));

const filters = [
  ['Da completare', 'UNFINISHED'],
  ['Tutti', undefined],
  ['Da produrre', 'pending'],
  ['In produzione', 'in_progress'],
  ['Completato', 'completed'],
] as const;

afterEach(() => { jest.restoreAllMocks(); });

it('B353 keeps five Italian production filters wrappable and selectable at 320 dp', async () => {
  const dimensions = Dimensions.get('window');
  jest.spyOn(Dimensions, 'get').mockReturnValue({ ...dimensions, width: 320 });
  const i18n = createInstance();
  await i18n.init({ lng: 'it-IT', resources: { 'it-IT': { processing } } });
  render(<I18nextProvider i18n={i18n}><ProductionPlanManagementScreen /></I18nextProvider>);
  await act(async () => {});

  // Jest does not lay out native glyphs. Check the rendered wrapping constraints
  // in both selected and unselected states, including the last option.
  const group = screen.root.findByProps({ accessibilityRole: 'radiogroup' });
  expect(StyleSheet.flatten(group.props.style)).toMatchObject({ flexDirection: 'row', flexWrap: 'wrap' });
  // The shared Paper mock forwards radio props without setting accessible.
  const radios = () => group.findAll((node: React.ReactElement<ViewProps>) =>
    typeof node.type === 'string' && node.props.accessibilityRole === 'radio',
  );
  expect(radios()).toHaveLength(5);
  const getPlans = jest.mocked(productionPlanApiClient.getProductionPlans);
  expect(getPlans).toHaveBeenLastCalledWith({ page: 1, size: 100, status: 'UNFINISHED' });
  expect(radios()[0].props['aria-checked']).toBe(true);
  // Return to the default filter only after selecting a different status.
  for (const [label, status] of [...filters.slice(1), filters[0]]) {
    const callsBeforePress = getPlans.mock.calls.length;
    await act(async () => { fireEvent.press(within(group).getByText(label)); });
    expect(getPlans).toHaveBeenCalledTimes(callsBeforePress + 1);
    expect(getPlans).toHaveBeenLastCalledWith({
      page: 1, size: 100, ...(status && { status }),
    });
    expect(radios().map(({ props }: { props: ViewProps }) => props.accessibilityLabel))
      .toEqual(filters.map(([name]) => name));
    for (const button of radios()) {
      const name = button.props.accessibilityLabel;
      expect(button.props['aria-checked']).toBe(name === label);
      expect(button).toHaveStyle({ maxWidth: '100%' });
      const style = StyleSheet.flatten(button.props.style);
      expect(style.width).toBeUndefined();
      expect(style.height).toBeUndefined();
      const text = within(button).getByText(name);
      expect(text.props.numberOfLines ?? 0).toBe(0);
    }
  }
});
