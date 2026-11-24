import { getIntlLocale } from '../../i18n/formatting';
import React, { useState, useCallback, useEffect, useMemo, useRef } from 'react';
import { View, StyleSheet, FlatList, RefreshControl, TouchableOpacity } from 'react-native';
import {
  Text,
  Appbar,
  Chip,
  Surface,
  Searchbar,
  SegmentedButtons,
  ActivityIndicator,
  IconButton,
  Badge,
} from 'react-native-paper';
import { useNavigation, useRoute, useFocusEffect } from '@react-navigation/native';
import type { RouteProp } from '@react-navigation/native';
import type { NativeStackNavigationProp } from '@react-navigation/native-stack';
import { ProcessingStackParamList } from '../../types/navigation';
import { alertApiClient } from '../../services/api/alertApiClient';
// equipmentApiClient alert methods are deprecated, use alertApiClient instead
import { useAuthStore } from '../../store/authStore';
import {  } from 'react-native';
import { appAlert } from '../../components/ui/AppDialog';
import { handleError, getErrorMsg } from '../../utils/errorHandler';
import { logger } from '../../utils/logger';
import { useTranslation } from 'react-i18next';
import { getFactoryId, getUserRole } from '../../types/auth';
import type { User } from '../../types/auth';
import { hasModulePermission } from '../../utils/permissionHelper';

// Create EquipmentAlerts context logger
const equipmentAlertsLogger = logger.createContextLogger('EquipmentAlerts');

// Types
type EquipmentAlertsScreenNavigationProp = NativeStackNavigationProp<
  ProcessingStackParamList,
  'EquipmentAlerts'
>;
type EquipmentAlertsScreenRouteProp = RouteProp<
  ProcessingStackParamList,
  'EquipmentAlerts'
>;

type AlertLevel = 'critical' | 'warning' | 'info';
type AlertStatus = 'active' | 'acknowledged' | 'resolved';

interface EquipmentAlert {
  id: string;
  equipmentId: string;
  equipmentName: string;
  alertType: string;
  level: AlertLevel;
  status: AlertStatus;
  message: string;
  details?: string;
  triggeredAt: Date;
  acknowledgedAt?: Date;
  acknowledgedBy?: string | number;
  resolvedAt?: Date;
  resolvedBy?: string | number;
}

type AlertWriteContext = {
  actorKey: string;
  factoryId: string;
  userId: number;
  alert: EquipmentAlert;
};

const getActorKey = (user: User | null): string => {
  const factoryId = getFactoryId(user) || 'none';
  return `${user?.id ?? 'none'}:${factoryId}:${getUserRole(user)}`;
};

/**
 * Equipment Alerts System Screen
 * P1-004: Equipment Alerts System
 *
 * Features:
 * - Alert list display (critical/warning/info)
 * - Alert status management (active/acknowledged/resolved)
 * - Alert acknowledgment and resolution
 * - Search and filtering
 * - Navigation to equipment details
 */
export default function EquipmentAlertsScreen() {
  const { t } = useTranslation('processing');
  const navigation = useNavigation<EquipmentAlertsScreenNavigationProp>();
  const route = useRoute<EquipmentAlertsScreenRouteProp>();
  const { equipmentId } = route.params || {};

  // Get user context. Update the identity during render so late callbacks are
  // invalidated before a following effect can start another request.
  const user = useAuthStore((state) => state.user);
  const actorKey = getActorKey(user);
  const actorRef = useRef({ actorKey, generation: 0 });
  const requestSequenceRef = useRef(0);
  const loadedAlertsRef = useRef<EquipmentAlert[]>([]);
  const [alertsActorKey, setAlertsActorKey] = useState<string | null>(null);
  if (actorRef.current.actorKey !== actorKey) {
    actorRef.current = { actorKey, generation: actorRef.current.generation + 1 };
    requestSequenceRef.current += 1;
    loadedAlertsRef.current = [];
  }

  // Data state
  const [alerts, setAlerts] = useState<EquipmentAlert[]>([]);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);

  // Filter state
  const [searchQuery, setSearchQuery] = useState('');
  const [levelFilter, setLevelFilter] = useState<AlertLevel | 'all'>('all');
  const [statusFilter, setStatusFilter] = useState<AlertStatus | 'all'>('active');
  const canReadEquipment = hasModulePermission(user, 'equipment', 'read');
  const canWriteEquipment = canReadEquipment && hasModulePermission(user, 'equipment', 'write');
  const visibleAlerts = alertsActorKey === actorKey && canReadEquipment ? alerts : [];
  const readLoadKey = `${actorKey}:${canReadEquipment ? 'read' : 'denied'}:${equipmentId ?? 'all'}:${levelFilter}:${statusFilter}`;
  const readLoadKeyRef = useRef(readLoadKey);
  if (readLoadKeyRef.current !== readLoadKey) {
    readLoadKeyRef.current = readLoadKey;
    requestSequenceRef.current += 1;
  }

  useEffect(() => {
    setAlerts([]);
    setAlertsActorKey(null);
    loadedAlertsRef.current = [];
    setSearchQuery('');
    setLevelFilter('all');
    setStatusFilter('active');
    setRefreshing(false);
  }, [actorKey]);

  const fetchAlerts = useCallback(async () => {
    const requestUser = useAuthStore.getState().user;
    const requestActorKey = getActorKey(requestUser);
    const requestFactoryId = getFactoryId(requestUser);
    const requestLoadKey = readLoadKey;
    const requestSequence = ++requestSequenceRef.current;
    const isCurrentRequest = () =>
      actorRef.current.actorKey === requestActorKey &&
      readLoadKeyRef.current === requestLoadKey &&
      requestSequenceRef.current === requestSequence;

    if (!requestFactoryId || !hasModulePermission(requestUser, 'equipment', 'read')) {
      if (isCurrentRequest()) {
        setAlerts([]);
        setAlertsActorKey(requestActorKey);
        loadedAlertsRef.current = [];
        setLoading(false);
      }
      return;
    }

    setLoading(true);
    try {
      // API integration - GET /equipment/alerts (with pagination and filtering)
      equipmentAlertsLogger.debug('Fetching equipment alerts list', {
        factoryId: requestFactoryId,
        statusFilter,
        equipmentId,
      });

      const response = await alertApiClient.getEquipmentAlerts({
        factoryId: requestFactoryId,
        status: statusFilter !== 'all' ? (statusFilter.toUpperCase() as 'ACTIVE' | 'ACKNOWLEDGED' | 'RESOLVED') : undefined,
        page: 1,
        size: 100,
      });

      // Safely access content, handle possible null/undefined from API
      const alertsContent = response?.data?.content ?? [];

      equipmentAlertsLogger.info('Equipment alerts loaded successfully', {
        alertCount: alertsContent.length,
      });

      // Transform API response to local format
      const transformedAlerts: EquipmentAlert[] = alertsContent
        .filter((alert) => alert.factoryId === requestFactoryId)
        .map((alert) => ({
        id: String(alert.id),
        equipmentId: String(alert.equipmentId),
        equipmentName: alert.equipmentName ?? 'Unknown Equipment',
        alertType: alert.alertType,
        level: alert.level.toLowerCase() as AlertLevel,
        status: alert.status.toLowerCase() as AlertStatus,
        message: alert.message,
        details: alert.details,
        triggeredAt: new Date(alert.triggeredAt),
        acknowledgedAt: alert.acknowledgedAt ? new Date(alert.acknowledgedAt) : undefined,
        acknowledgedBy: alert.acknowledgedBy,
        resolvedAt: alert.resolvedAt ? new Date(alert.resolvedAt) : undefined,
        resolvedBy: alert.resolvedBy ?? undefined,
        }));

      // Filter by equipmentId if provided
      let filteredAlerts = equipmentId
        ? transformedAlerts.filter((a) => a.equipmentId === equipmentId)
        : transformedAlerts;

      // Filter by level
      if (levelFilter !== 'all') {
        filteredAlerts = filteredAlerts.filter((a) => a.level === levelFilter);
      }

      if (!isCurrentRequest()) return;
      setAlerts(filteredAlerts);
      setAlertsActorKey(requestActorKey);
      loadedAlertsRef.current = filteredAlerts;

    } catch (error) {
      if (!isCurrentRequest()) return;
      equipmentAlertsLogger.error('Failed to load equipment alerts', error, {
        factoryId: requestFactoryId,
        statusFilter,
      });
      appAlert(t('equipmentAlerts.messages.loadFailed'), getErrorMsg(error) || t('equipmentAlerts.messages.loadError'));
      setAlerts([]);
      setAlertsActorKey(requestActorKey);
      loadedAlertsRef.current = [];
    } finally {
      if (isCurrentRequest()) setLoading(false);
    }
  }, [actorKey, equipmentId, levelFilter, statusFilter, readLoadKey, t]);

  useFocusEffect(
    useCallback(() => {
      void fetchAlerts();
    }, [fetchAlerts])
  );

  const getLiveWriteContext = useCallback((alertId: string, statuses: AlertStatus[]): AlertWriteContext | null => {
    const liveUser = useAuthStore.getState().user;
    const liveActorKey = getActorKey(liveUser);
    const liveFactoryId = getFactoryId(liveUser);
    const alert = loadedAlertsRef.current.find((item) => item.id === alertId);
    if (
      !liveUser ||
      liveActorKey !== actorRef.current.actorKey ||
      !liveFactoryId ||
      !hasModulePermission(liveUser, 'equipment', 'read') ||
      !hasModulePermission(liveUser, 'equipment', 'write') ||
      !alert ||
      !statuses.includes(alert.status)
    ) {
      return null;
    }
    return { actorKey: liveActorKey, factoryId: liveFactoryId, userId: liveUser.id, alert };
  }, []);

  const isLiveWriteContext = (context: AlertWriteContext): boolean => {
    const liveUser = useAuthStore.getState().user;
    return (
      getActorKey(liveUser) === context.actorKey &&
      actorRef.current.actorKey === context.actorKey &&
      getFactoryId(liveUser) === context.factoryId &&
      hasModulePermission(liveUser, 'equipment', 'read') &&
      hasModulePermission(liveUser, 'equipment', 'write') &&
      loadedAlertsRef.current.some(
        (item) => item.id === context.alert.id && item.status === context.alert.status
      )
    );
  };

  const handleRefresh = async () => {
    const refreshActorKey = getActorKey(useAuthStore.getState().user);
    if (refreshActorKey !== actorRef.current.actorKey) return;
    setRefreshing(true);
    await fetchAlerts();
    if (
      refreshActorKey === actorRef.current.actorKey &&
      getActorKey(useAuthStore.getState().user) === refreshActorKey
    ) {
      setRefreshing(false);
    }
  };

  const handleAlertPress = (alert: EquipmentAlert) => {
    const liveUser = useAuthStore.getState().user;
    const canonicalAlert = loadedAlertsRef.current.find((item) => item.id === alert.id);
    if (
      getActorKey(liveUser) !== actorRef.current.actorKey ||
      !getFactoryId(liveUser) ||
      !hasModulePermission(liveUser, 'equipment', 'read') ||
      !canonicalAlert
    ) return;
    navigation.navigate('EquipmentDetail', { equipmentId: parseInt(canonicalAlert.equipmentId, 10) });
  };

  const handleAcknowledge = async (alertId: string) => {
    const context = getLiveWriteContext(alertId, ['active']);
    if (!context) return;
    try {
      equipmentAlertsLogger.debug('Acknowledging alert', { alertId });

      const response = await alertApiClient.acknowledgeAlert({
        factoryId: context.factoryId,
        alertId,
        acknowledgedBy: context.userId,
      });

      if (!isLiveWriteContext(context)) return;
      if (response.success) {
        equipmentAlertsLogger.info('Alert acknowledged successfully', { alertId });
        appAlert(t('equipmentAlerts.messages.acknowledgeSuccess'), t('equipmentAlerts.messages.acknowledgeMessage'));
        // Refresh alerts list
        await fetchAlerts();
      }
    } catch (error) {
      if (!isLiveWriteContext(context)) return;
      equipmentAlertsLogger.error('Failed to acknowledge alert', error, { alertId });
      const errorMessage = getErrorMsg(error) || t('equipmentAlerts.messages.acknowledgeError');
      appAlert(t('equipmentAlerts.messages.acknowledgeFailed'), errorMessage);
    }
  };

  const handleResolve = async (alertId: string) => {
    const context = getLiveWriteContext(alertId, ['active', 'acknowledged']);
    if (!context) return;
    appAlert(
      t('equipmentAlerts.messages.resolveTitle'),
      t('equipmentAlerts.messages.resolvePrompt'),
      [
        {
          text: t('common.cancel'),
          style: 'cancel',
        },
        {
          text: t('common.confirm'),
          onPress: async () => {
            const currentContext = getLiveWriteContext(alertId, ['active', 'acknowledged']);
            if (!currentContext || currentContext.actorKey !== context.actorKey) return;
            try {
              equipmentAlertsLogger.debug('Resolving alert', { alertId });

              const response = await alertApiClient.resolveAlert({
                factoryId: currentContext.factoryId,
                alertId,
                resolvedBy: currentContext.userId,
              });

              if (!isLiveWriteContext(currentContext)) return;
              if (response.success) {
                equipmentAlertsLogger.info('Alert resolved successfully', { alertId });
                appAlert(t('equipmentAlerts.messages.resolveSuccess'), t('equipmentAlerts.messages.resolveMessage'));
                // Refresh alerts list
                await fetchAlerts();
              }
            } catch (error) {
              if (!isLiveWriteContext(currentContext)) return;
              equipmentAlertsLogger.error('Failed to resolve alert', error, { alertId });
              const errorMessage = getErrorMsg(error) || t('equipmentAlerts.messages.resolveError');
              appAlert(t('equipmentAlerts.messages.resolveFailed'), errorMessage);
            }
          },
        },
      ]
    );
  };

  // Helper functions
  const getLevelLabel = (level: AlertLevel): string => {
    return t(`equipmentAlerts.level.${level}`);
  };

  const getLevelColor = (level: AlertLevel): string => {
    switch (level) {
      case 'critical':
        return '#F44336';
      case 'warning':
        return '#FF9800';
      case 'info':
        return '#2196F3';
    }
  };

  const getLevelIcon = (level: AlertLevel): string => {
    switch (level) {
      case 'critical':
        return 'alert-circle';
      case 'warning':
        return 'alert';
      case 'info':
        return 'information';
    }
  };

  const getStatusLabel = (status: AlertStatus): string => {
    return t(`equipmentAlerts.status.${status}`);
  };

  const getStatusColor = (status: AlertStatus): string => {
    switch (status) {
      case 'active':
        return '#F44336';
      case 'acknowledged':
        return '#FF9800';
      case 'resolved':
        return '#4CAF50';
    }
  };

  // Statistics
  const criticalCount = visibleAlerts.filter(
    (a) => a.level === 'critical' && a.status === 'active'
  ).length;
  const warningCount = visibleAlerts.filter(
    (a) => a.level === 'warning' && a.status === 'active'
  ).length;
  const activeCount = visibleAlerts.filter((a) => a.status === 'active').length;

  // Filter data based on search query
  const filteredAlerts = useMemo(() => visibleAlerts.filter(
    (item) =>
      item.equipmentName.toLowerCase().includes(searchQuery.toLowerCase()) ||
      item.alertType.toLowerCase().includes(searchQuery.toLowerCase()) ||
      item.message.toLowerCase().includes(searchQuery.toLowerCase())
  ), [visibleAlerts, searchQuery]);

  // Render item
  const renderItem = useCallback(({ item }: { item: EquipmentAlert }) => (
    <TouchableOpacity onPress={() => handleAlertPress(item)}>
      <Surface style={styles.card} elevation={1}>
        <View style={styles.cardHeader}>
          <View style={styles.cardHeaderLeft}>
            <IconButton
              icon={getLevelIcon(item.level)}
              size={24}
              iconColor={getLevelColor(item.level)}
              style={styles.levelIcon}
            />
            <View style={styles.headerInfo}>
              <Text variant="titleMedium" style={styles.equipmentName}>
                {item.equipmentName}
              </Text>
              <Text variant="bodySmall" style={styles.alertType}>
                {item.alertType}
              </Text>
            </View>
          </View>
          <View style={styles.cardHeaderRight}>
            <Chip
              mode="flat"
              style={[
                styles.levelChip,
                { backgroundColor: getLevelColor(item.level) + '20' },
              ]}
              textStyle={[
                styles.levelChipText,
                { color: getLevelColor(item.level) },
              ]}
            >
              {getLevelLabel(item.level)}
            </Chip>
          </View>
        </View>

        <View style={styles.cardBody}>
          <Text style={styles.message}>{item.message}</Text>
          {item.details && (
            <Text style={styles.details}>{item.details}</Text>
          )}

          <View style={styles.metaRow}>
            <Chip
              mode="flat"
              style={[
                styles.statusChip,
                { backgroundColor: getStatusColor(item.status) + '20' },
              ]}
              textStyle={[
                styles.statusChipText,
                { color: getStatusColor(item.status) },
              ]}
            >
              {getStatusLabel(item.status)}
            </Chip>
            <Text style={styles.timestamp}>
              {item.triggeredAt.toLocaleString(getIntlLocale(), {
                month: 'short',
                day: 'numeric',
                hour: '2-digit',
                minute: '2-digit',
              })}
            </Text>
          </View>

          {item.acknowledgedBy && (
            <Text style={styles.acknowledgedInfo}>
              {t('equipmentAlerts.acknowledgedInfo')} · {item.acknowledgedBy} ·{' '}
              {item.acknowledgedAt?.toLocaleString(getIntlLocale(), {
                month: 'short',
                day: 'numeric',
                hour: '2-digit',
                minute: '2-digit',
              })}
            </Text>
          )}

          {canWriteEquipment && item.status === 'active' && (
            <View style={styles.actions}>
              <IconButton
                icon="check"
                size={20}
                mode="contained"
                containerColor="#FF9800"
                iconColor="#FFF"
                onPress={() => handleAcknowledge(item.id)}
              />
              <IconButton
                icon="check-all"
                size={20}
                mode="contained"
                containerColor="#4CAF50"
                iconColor="#FFF"
                onPress={() => handleResolve(item.id)}
              />
            </View>
          )}

          {canWriteEquipment && item.status === 'acknowledged' && (
            <View style={styles.actions}>
              <IconButton
                icon="check-all"
                size={20}
                mode="contained"
                containerColor="#4CAF50"
                iconColor="#FFF"
                onPress={() => handleResolve(item.id)}
              />
            </View>
          )}
        </View>
      </Surface>
    </TouchableOpacity>
  ), [handleAlertPress, handleAcknowledge, handleResolve, getLevelIcon, getLevelColor, getLevelLabel, getStatusColor, getStatusLabel, t]);

  // Empty state
  const renderEmpty = () => (
    <View style={styles.emptyContainer}>
      <IconButton icon="bell-off-outline" size={64} iconColor="#BDBDBD" />
      <Text variant="bodyLarge" style={styles.emptyText}>
        {t('equipmentAlerts.empty.title')}
      </Text>
      <Text variant="bodySmall" style={styles.emptyHint}>
        {t('equipmentAlerts.empty.description')}
      </Text>
    </View>
  );

  return (
    <View style={styles.container}>
      <Appbar.Header elevated>
        <Appbar.BackAction onPress={() => navigation.goBack()} />
        <Appbar.Content title={t('equipmentAlerts.title')} />
        {activeCount > 0 && (
          <Badge size={24} style={styles.badge}>
            {activeCount}
          </Badge>
        )}
      </Appbar.Header>

      {/* Statistics Bar */}
      <Surface style={styles.statsBar} elevation={1}>
        <View style={styles.statItem}>
          <Text style={styles.statValue}>{criticalCount}</Text>
          <Text style={[styles.statLabel, { color: '#F44336' }]}>{t('equipmentAlerts.statsBar.critical')}</Text>
        </View>
        <View style={styles.statDivider} />
        <View style={styles.statItem}>
          <Text style={styles.statValue}>{warningCount}</Text>
          <Text style={[styles.statLabel, { color: '#FF9800' }]}>{t('equipmentAlerts.statsBar.warning')}</Text>
        </View>
        <View style={styles.statDivider} />
        <View style={styles.statItem}>
          <Text style={styles.statValue}>{activeCount}</Text>
          <Text style={styles.statLabel}>{t('equipmentAlerts.statsBar.active')}</Text>
        </View>
      </Surface>

      <Searchbar
        placeholder={t('equipmentAlerts.searchPlaceholder')}
        onChangeText={setSearchQuery}
        value={searchQuery}
        style={styles.searchbar}
      />

      <SegmentedButtons
        value={statusFilter}
        onValueChange={(value) => setStatusFilter(value as AlertStatus | 'all')}
        buttons={[
          { value: 'active', label: t('equipmentAlerts.filters.active') },
          { value: 'acknowledged', label: t('equipmentAlerts.filters.acknowledged') },
          { value: 'resolved', label: t('equipmentAlerts.filters.resolved') },
          { value: 'all', label: t('equipmentAlerts.filters.all') },
        ]}
        style={styles.segmentedButtons}
      />

      {loading ? (
        <View style={styles.loadingContainer}>
          <ActivityIndicator size="large" />
          <Text style={styles.loadingText}>{t('equipmentAlerts.loading')}</Text>
        </View>
      ) : (
        <FlatList
          data={filteredAlerts}
          renderItem={renderItem}
          keyExtractor={(item) => item.id}
          contentContainerStyle={styles.listContent}
          refreshControl={
            <RefreshControl refreshing={refreshing} onRefresh={handleRefresh} />
          }
          ListEmptyComponent={renderEmpty}
        />
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  container: {
    flex: 1,
    backgroundColor: '#F5F5F5',
  },
  badge: {
    position: 'absolute',
    top: 8,
    right: 16,
    backgroundColor: '#F44336',
  },
  statsBar: {
    flexDirection: 'row',
    backgroundColor: '#FFF',
    paddingVertical: 16,
    paddingHorizontal: 24,
  },
  statItem: {
    flex: 1,
    alignItems: 'center',
  },
  statValue: {
    fontSize: 24,
    fontWeight: '700',
    color: '#212121',
    marginBottom: 4,
  },
  statLabel: {
    fontSize: 12,
    color: '#666',
  },
  statDivider: {
    width: 1,
    backgroundColor: '#E0E0E0',
  },
  searchbar: {
    margin: 16,
    marginBottom: 8,
  },
  segmentedButtons: {
    marginHorizontal: 16,
    marginBottom: 12,
  },
  loadingContainer: {
    flex: 1,
    justifyContent: 'center',
    alignItems: 'center',
    padding: 32,
  },
  loadingText: {
    marginTop: 16,
    color: '#666',
  },
  listContent: {
    padding: 16,
    paddingTop: 8,
    paddingBottom: 100,
  },
  card: {
    backgroundColor: '#FFF',
    borderRadius: 12,
    padding: 16,
    marginBottom: 12,
  },
  cardHeader: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'flex-start',
    marginBottom: 12,
  },
  cardHeaderLeft: {
    flexDirection: 'row',
    alignItems: 'flex-start',
    flex: 1,
  },
  cardHeaderRight: {},
  levelIcon: {
    margin: 0,
    marginRight: 8,
  },
  headerInfo: {
    flex: 1,
  },
  equipmentName: {
    fontWeight: '600',
    color: '#212121',
  },
  alertType: {
    color: '#666',
    marginTop: 2,
  },
  levelChip: {
    alignSelf: 'flex-start',
  },
  levelChipText: {
    fontWeight: '600',
    fontSize: 11,
  },
  cardBody: {
    gap: 8,
  },
  message: {
    fontSize: 14,
    fontWeight: '500',
    color: '#212121',
    lineHeight: 20,
  },
  details: {
    fontSize: 13,
    color: '#666',
    lineHeight: 18,
  },
  metaRow: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'center',
    marginTop: 4,
  },
  statusChip: {},
  statusChipText: {
    fontWeight: '600',
    fontSize: 11,
  },
  timestamp: {
    fontSize: 12,
    color: '#999',
  },
  acknowledgedInfo: {
    fontSize: 12,
    color: '#666',
    fontStyle: 'italic',
  },
  actions: {
    flexDirection: 'row',
    justifyContent: 'flex-end',
    gap: 8,
    marginTop: 8,
  },
  emptyContainer: {
    flex: 1,
    justifyContent: 'center',
    alignItems: 'center',
    paddingVertical: 64,
  },
  emptyText: {
    color: '#9E9E9E',
    marginBottom: 8,
    marginTop: 16,
  },
  emptyHint: {
    color: '#BDBDBD',
  },
});
