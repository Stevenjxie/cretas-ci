/**
 * AttachmentList — 列出某实体的全部附件 (缩略图 + 文件名 + 上传时间).
 *
 * 用法:
 *   <AttachmentList entityType="PURCHASE_ORDER" entityId={order.id} refreshKey={x} />
 *
 * @author Cretas Team — Track C
 * @since 2026-05-15 (C-ATT-1 Day 4)
 */

import React, { useEffect, useRef, useState } from 'react';
import { View, StyleSheet, Image, FlatList, TouchableOpacity, Linking, Modal, Dimensions } from 'react-native';
import { Text, ActivityIndicator, Button, Card, IconButton, TouchableRipple } from 'react-native-paper';
import { useTranslation } from 'react-i18next';
import { attachmentApi, Attachment, AttachmentEntityType } from '../../services/api/attachmentApi';

function isViewableImage(a: Attachment): boolean {
  const pdf = a.fileType?.split(';', 1)[0]?.trim().toLowerCase() === 'application/pdf' || /\.pdf$/i.test(a.fileName);
  return !pdf && (a.fileCategory === 'PHOTO' || !!a.thumbnailUrl);
}

interface Props {
  entityType: AttachmentEntityType;
  entityId: string;
  factoryId?: string;
  /** 当父组件需触发刷新, 改这个值. */
  refreshKey?: number;
  onDelete?: (att: Attachment) => void;
  emptyText?: string;
}

export function AttachmentList({ entityType, entityId, factoryId, refreshKey, onDelete, emptyText }: Props) {
  const { t } = useTranslation('common');
  const [list, setList] = useState<Attachment[]>([]);
  const [loading, setLoading] = useState(false);
  /** 列表**加载**失败 —— 没有列表可显示, 才允许整块替换成错误文案。 */
  const [loadError, setLoadError] = useState<string | null>(null);
  /**
   * 单次**操作**失败(打开/删除)。
   * ⛔ 不能再塞进 loadError: 原来打开失败会把整个附件列表替换成一行红字,
   * 而且 error 只在 entityId/refreshKey 变化时才清 —— 点一次打不开的图,
   * 缩略图就**整屏消失且回不来**, 比「打不开」更像「图没了」。
   */
  const [actionError, setActionError] = useState<string | null>(null);
  /** 应用内全屏预览的那张图; null = 不展示。 */
  const [preview, setPreview] = useState<Attachment | null>(null);
  const [previewUrl, setPreviewUrl] = useState<string | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [previewError, setPreviewError] = useState<string | null>(null);
  const requestVersion = useRef(0);

  useEffect(() => {
    let cancelled = false;
    setPreview(null);
    setPreviewUrl(null);
    setActionError(null);
    setLoading(true);
    setLoadError(null);
    attachmentApi
      .list(entityType, entityId, factoryId)
      .then((data) => {
        if (!cancelled) setList(data);
      })
      .catch((e) => {
        if (!cancelled) setLoadError(e?.message ?? '加载附件失败');
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
      requestVersion.current += 1;
    };
  }, [entityType, entityId, factoryId, refreshKey]);

  const open = async (a: Attachment) => {
    const version = ++requestVersion.current;
    const image = isViewableImage(a);
    setActionError(null);
    if (image) {
      setPreviewLoading(true);
      setPreviewError(null);
      setPreviewUrl(null);
      setPreview(a);
    }
    try {
      const url = await attachmentApi.getSignedDownloadUrl(a.id, factoryId);
      if (version !== requestVersion.current) return;
      if (image) {
        setPreviewUrl(url);
      } else {
        await Linking.openURL(url).catch(() => { throw new Error(t('attachment.openFailed')); });
      }
    } catch (failure: unknown) {
      if (version !== requestVersion.current) return;
      const message = failure instanceof Error ? failure.message : t('attachment.openFailed');
      if (image) {
        setPreviewLoading(false);
        setPreviewError(message);
      } else {
        setActionError(message);
      }
    }
  };

  const closePreview = () => {
    requestVersion.current += 1;
    setPreview(null);
    setPreviewUrl(null);
    setPreviewLoading(false);
    setPreviewError(null);
  };

  const handleDelete = async (a: Attachment) => {
    try {
      await attachmentApi.delete(a.id, factoryId);
      setList((prev) => prev.filter((x) => x.id !== a.id));
      onDelete?.(a);
    } catch (e: unknown) {
      const msg = e instanceof Error ? e.message : '删除失败';
      setActionError(msg);
    }
  };

  if (loading) {
    return (
      <View style={styles.center}>
        <ActivityIndicator size="small" />
      </View>
    );
  }

  // 只有「列表加载失败」才整块换成错误 —— 操作失败走上方横幅, 列表留着。
  if (loadError) {
    return <Text style={styles.error}>{loadError}</Text>;
  }

  if (list.length === 0) {
    return <Text style={styles.empty}>{emptyText ?? '暂无附件'}</Text>;
  }

  return (
    <View>
      {actionError ? (
        <TouchableOpacity onPress={() => setActionError(null)} accessibilityLabel="关闭错误提示">
          <Text style={styles.error}>{actionError}（点此关闭）</Text>
        </TouchableOpacity>
      ) : null}

      <Modal
        visible={preview !== null}
        transparent={false}
        animationType="fade"
        onRequestClose={closePreview}
      >
        <View style={styles.previewBackdrop}>
          <View style={styles.previewHeader}>
            <Text numberOfLines={1} style={styles.previewTitle}>
              {preview?.fileName ?? ''}
            </Text>
            <IconButton
              icon="close"
              iconColor="#fff"
              onPress={closePreview}
              accessibilityLabel={t('buttons.close')}
            />
          </View>

          {previewUrl ? (
            <Image
              testID="attachment-preview-image"
              source={{ uri: previewUrl }}
              style={styles.previewImage}
              resizeMode="contain"
              onLoadStart={() => setPreviewLoading(true)}
              onLoadEnd={() => setPreviewLoading(false)}
              onError={() => {
                setPreviewLoading(false);
                setPreviewUrl(null);
                setPreviewError(t('attachment.openFailed'));
              }}
            />
          ) : null}

          {previewLoading && !previewError ? (
            <View style={styles.previewOverlay} pointerEvents="none">
              <ActivityIndicator size="large" />
              <Text style={styles.previewHint}>{t('status.loading')}</Text>
            </View>
          ) : null}

          {previewError ? (
            <View style={styles.previewOverlay}>
              <Text style={styles.previewHint}>{previewError}</Text>
              <Button mode="contained" onPress={() => { if (preview) void open(preview); }}>
                {t('buttons.retry')}
              </Button>
            </View>
          ) : null}
        </View>
      </Modal>

      <FlatList
      data={list}
      keyExtractor={(item) => item.id}
      scrollEnabled={false}
      renderItem={({ item }) => (
        <Card style={styles.card}>
          <View style={styles.row}>
            <TouchableRipple
              testID={`attachment-open-${item.id}`}
              accessibilityLabel={item.fileName}
              onPress={() => { void open(item); }}
              style={styles.thumbBox}
            >
              <View style={[styles.thumb, styles.fileIcon]}>
                <Text style={styles.fileIconText}>{getCategoryIcon(item.fileCategory)}</Text>
              </View>
            </TouchableRipple>
            <View style={styles.meta}>
              <Text numberOfLines={1} style={styles.fileName}>
                {item.fileName}
              </Text>
              <Text style={styles.subText}>
                {formatSize(item.fileSize)} · {formatTime(item.uploadedAt)}
              </Text>
              {item.description ? (
                <Text numberOfLines={2} style={styles.subText}>
                  {item.description}
                </Text>
              ) : null}
            </View>
            <IconButton icon="delete-outline" onPress={() => handleDelete(item)} accessibilityLabel="删除附件" />
          </View>
        </Card>
      )}
      />
    </View>
  );
}

function getCategoryIcon(c: Attachment['fileCategory']): string {
  switch (c) {
    case 'VIDEO':
      return '🎬';
    case 'DOCUMENT':
      return '📄';
    case 'VOUCHER':
      return '🧾';
    case 'SIGNATURE':
      return '✍️';
    default:
      return '📎';
  }
}

function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}

function formatTime(iso: string): string {
  try {
    const d = new Date(iso);
    return `${d.getMonth() + 1}/${d.getDate()} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
  } catch {
    return iso;
  }
}

const styles = StyleSheet.create({
  card: { marginVertical: 4, padding: 8 },
  row: { flexDirection: 'row', alignItems: 'center' },
  thumbBox: { marginRight: 12 },
  thumb: { width: 56, height: 56, borderRadius: 6, backgroundColor: '#e8e8e8' },
  fileIcon: { justifyContent: 'center', alignItems: 'center' },
  fileIconText: { fontSize: 24 },
  meta: { flex: 1 },
  fileName: { fontWeight: '600', fontSize: 14 },
  subText: { fontSize: 12, color: '#666', marginTop: 2 },
  center: { padding: 16, alignItems: 'center' },
  empty: { padding: 16, color: '#999', textAlign: 'center' },
  error: { padding: 16, color: '#d32f2f', textAlign: 'center' },
  previewBackdrop: { flex: 1, backgroundColor: '#000' },
  previewHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    paddingLeft: 16,
  },
  previewTitle: { flex: 1, color: '#fff', fontSize: 14 },
  previewImage: {
    width: Dimensions.get('window').width,
    flex: 1,
  },
  previewOverlay: {
    ...StyleSheet.absoluteFillObject,
    alignItems: 'center',
    justifyContent: 'center',
  },
  previewHint: { color: '#fff', marginTop: 12, fontSize: 14 },
  previewFallback: {
    color: '#4da3ff',
    marginTop: 16,
    fontSize: 15,
    textDecorationLine: 'underline',
  },
});
