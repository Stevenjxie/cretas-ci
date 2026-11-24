import { apiClient } from './apiClient';
import { getBusinessFileUrl } from './privateFileApi';
import { getCurrentFactoryId } from '../../utils/factoryIdHelper';
import type { SupplierDeliveryNote, CreateSupplierDeliveryRequest, SupplierDeliveryStatus, SupplierDeliveryLine, RejectSupplierDeliveryRequest, SupplierDeliveryOcrRequest, ProcurementConfirmRequest } from '../../types/inventorySupplierDelivery';

/** Factory supplier delivery / warehouse receiving API. */
class InventorySupplierDeliveryApiClient {
  private basePath(factoryId?: string) { const id = getCurrentFactoryId(factoryId); if (!id) throw new Error('factoryId is required'); return `/api/mobile/${id}/warehouse/supplier-delivery-notes`; }
  getPhotoDownloadUrl(noteId: string, factoryId?: string): Promise<string> {
    return getBusinessFileUrl(`${this.basePath(factoryId)}/${encodeURIComponent(noteId)}/photo/download-url`);
  }
  async getSupplierDeliveryNotes(params?: { status?: SupplierDeliveryStatus; page?: number; size?: number; factoryId?: string }) { const { factoryId, ...query } = params || {}; const res = await apiClient.get<any>(this.basePath(factoryId), { params: query }); const payload = res?.data ?? res; return { data: Array.isArray(payload?.content) ? payload.content : [], totalElements: payload?.totalElements ?? 0 }; }
  async getSupplierDeliveryNote(noteId: string, factoryId?: string): Promise<SupplierDeliveryNote> { const res = await apiClient.get<any>(`${this.basePath(factoryId)}/${noteId}`); return res?.data ?? res; }
  async createSupplierDelivery(data: CreateSupplierDeliveryRequest, factoryId?: string): Promise<SupplierDeliveryNote> { const res = await apiClient.post<any>(`${this.basePath(factoryId)}/manual`, data); return res?.data ?? res; }
  async parseSupplierDeliveryOcr(request: SupplierDeliveryOcrRequest): Promise<SupplierDeliveryNote> { const formData = new FormData(); formData.append('photo', { uri: request.fileUri, name: request.fileName || `supplier_delivery_${Date.now()}.jpg`, type: request.mimeType || 'image/jpeg' } as unknown as Blob); if (request.deliveryDate) formData.append('deliveryDate', request.deliveryDate); if (request.supplierId) formData.append('supplierId', request.supplierId); const res = await apiClient.post<{ success?: boolean; data?: SupplierDeliveryNote; message?: string }>(`${this.basePath(request.factoryId)}/ocr-parse`, formData, { headers: { 'Content-Type': 'multipart/form-data' } }); if (res.success === false || !res.data) throw new Error(res.message || '送货单 OCR 识别失败'); return res.data; }
  async confirmSupplierDelivery(noteId: string, factoryId?: string): Promise<SupplierDeliveryNote> { const res = await apiClient.post<any>(`${this.basePath(factoryId)}/${noteId}/confirm`); return res?.data ?? res; }
  async updateSupplierDeliveryLines(noteId: string, lines: SupplierDeliveryLine[], factoryId?: string): Promise<SupplierDeliveryNote> { const res = await apiClient.put<{ data: SupplierDeliveryNote }>(`${this.basePath(factoryId)}/${noteId}/lines`, lines); return res.data; }
  async rejectSupplierDelivery(noteId: string, data: RejectSupplierDeliveryRequest, factoryId?: string): Promise<SupplierDeliveryNote> { const res = await apiClient.put<{ data: SupplierDeliveryNote }>(`${this.basePath(factoryId)}/${noteId}/reject`, data); return res.data; }
  async deleteSupplierDelivery(noteId: string, factoryId?: string): Promise<void> { await apiClient.delete(`${this.basePath(factoryId)}/${noteId}`); }
  async submitPriceAnomalyApproval(noteId: string, factoryId?: string): Promise<SupplierDeliveryNote> { const res = await apiClient.post<any>(`${this.basePath(factoryId)}/${noteId}/price-anomaly/submit`); return res?.data ?? res; }
  async approvePriceAnomaly(noteId: string, comment?: string, factoryId?: string): Promise<SupplierDeliveryNote> { const res = await apiClient.post<any>(`${this.basePath(factoryId)}/${noteId}/price-anomaly/approve`, { comment }); return res?.data ?? res; }
  async rejectPriceAnomaly(noteId: string, comment?: string, factoryId?: string): Promise<SupplierDeliveryNote> { const res = await apiClient.post<any>(`${this.basePath(factoryId)}/${noteId}/price-anomaly/reject`, { comment }); return res?.data ?? res; }
  async getPendingPriceAnomalyApprovals(params?: { page?: number; size?: number; factoryId?: string }) { const { factoryId, ...query } = params || {}; const res = await apiClient.get<any>(`${this.basePath(factoryId)}/price-anomaly/pending`, { params: query }); const payload = res?.data ?? res; return { data: Array.isArray(payload?.content) ? payload.content : [], totalElements: payload?.totalElements ?? 0 }; }
  async createProcurementDelivery(data: ProcurementConfirmRequest, factoryId?: string): Promise<SupplierDeliveryNote> { const res = await apiClient.post<any>(`${this.basePath(factoryId)}/procurement-confirm`, data); return res?.data ?? res; }
}
export const inventorySupplierDeliveryApiClient = new InventorySupplierDeliveryApiClient();
