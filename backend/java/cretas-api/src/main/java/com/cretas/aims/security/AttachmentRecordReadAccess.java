package com.cretas.aims.security;

import com.cretas.aims.entity.Attachment;
import com.cretas.aims.entity.Attachment.EntityType;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.finance.InvoiceService;
import com.cretas.aims.service.finance.PaymentRecordService;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.repository.inventory.SalesOrderSuppliedMaterialRequirementRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.EnumSet;
import java.util.Objects;

/** Record visibility in addition to the entity-type permission on the attachment itself. */
@Component
@RequiredArgsConstructor
public class AttachmentRecordReadAccess {
    private static final EnumSet<EntityType> SCOPED = EnumSet.of(EntityType.CUSTOMER, EntityType.CUSTOMER_TRACKING,
            EntityType.SALES_ORDER, EntityType.SHIPMENT, EntityType.INVOICE, EntityType.PAYMENT_VOUCHER, EntityType.RECEIPT,
            EntityType.CUSTOMER_SUPPLIED_RECEIPT, EntityType.PURCHASE_ORDER, EntityType.PURCHASE_RECEIPT);

    private final CustomerService customerService;
    private final SalesService salesService;
    private final InvoiceService invoiceService;
    private final PaymentRecordService paymentService;
    private final com.cretas.aims.repository.CustomerTrackingRecordRepository customerTracking;
    private final DataScopeResolver dataScopeResolver;
    private final PurchaseService purchaseService;
    private final SalesOrderSuppliedMaterialRequirementRepository suppliedMaterialRequirements;

    public static boolean requiresRecordScope(Attachment attachment) {
        return SCOPED.contains(attachment.getEntityType());
    }

    public void require(String factoryId, Attachment attachment) {
        if (!factoryId.equals(attachment.getFactoryId())) throw missingReference();
        String id = attachment.getEntityId();
        switch (attachment.getEntityType()) {
            case CUSTOMER -> requireCustomer(factoryId, id);
            case SALES_ORDER -> requireOrder(factoryId, id);
            case SHIPMENT -> requireShipment(factoryId, salesService.getDeliveryRecordById(factoryId, id));
            case INVOICE -> requireOrder(factoryId, invoiceService.getInvoice(factoryId, id).getSalesOrderId());
            case PAYMENT_VOUCHER, RECEIPT -> paymentService.getPayment(factoryId, id);
            case CUSTOMER_SUPPLIED_RECEIPT -> {
                var requirement = suppliedMaterialRequirements.findById(id)
                        .filter(value -> factoryId.equals(value.getFactoryId()))
                        .orElseThrow(this::missingReference);
                if (!isReceiptUploader(factoryId, attachment)) requireOrder(factoryId, requirement.getSalesOrderId());
            }
            case PURCHASE_ORDER -> requirePurchaseOrder(factoryId, id);
            case PURCHASE_RECEIPT -> {
                var receipt = purchaseService.getReceiveRecordById(factoryId, id);
                if (isReceiptUploader(factoryId, attachment)) return;
                String orderId = receipt.getPurchaseOrderId();
                if (orderId == null || orderId.isBlank()) {
                    dataScopeResolver.assertCanAccess(factoryId, receipt.getReceivedBy());
                } else {
                    requirePurchaseOrder(factoryId, orderId);
                }
            }
            case CUSTOMER_TRACKING -> {
                long trackingId;
                try {
                    trackingId = Long.parseLong(id);
                } catch (NumberFormatException invalid) {
                    throw missingReference();
                }
                var record = customerTracking.findById(trackingId)
                        .filter(value -> factoryId.equals(value.getFactoryId()) && value.getDeletedAt() == null)
                        .orElseThrow(this::missingReference);
                requireCustomer(factoryId, record.getCustomerId());
            }
            default -> { }
        }
    }

    private boolean isReceiptUploader(String factoryId, Attachment attachment) {
        return AuthenticatedActor.fromCurrentExecution()
                .filter(actor -> actor.type() == AuthenticatedActorType.FACTORY_USER)
                .filter(actor -> factoryId.equals(actor.factoryId()))
                .filter(actor -> Objects.equals(actor.id(), attachment.getUploadedBy()))
                .isPresent();
    }

    public void requireShipment(String factoryId, SalesDeliveryRecord shipment) {
        String orderId = shipment.getSalesOrderId();
        if (orderId != null && !orderId.isBlank()) {
            requireOrder(factoryId, orderId);
        } else {
            String customerId = shipment.getCustomerId();
            requireCustomer(factoryId, customerId);
        }
    }

    public void requireCustomer(String factoryId, String customerId) {
        if (customerId == null || customerId.isBlank()) throw missingReference();
        var customer = customerService.getCustomerById(factoryId, customerId);
        dataScopeResolver.assertCanAccess(factoryId, customer.getCreatedBy());
    }

    private void requireOrder(String factoryId, String orderId) {
        if (orderId == null || orderId.isBlank()) throw missingReference();
        var order = salesService.getSalesOrderById(factoryId, orderId);
        dataScopeResolver.assertCanAccess(factoryId, order.getCreatedBy());
    }

    private void requirePurchaseOrder(String factoryId, String orderId) {
        if (orderId == null || orderId.isBlank()) throw missingReference();
        var order = purchaseService.getPurchaseOrderById(factoryId, orderId);
        dataScopeResolver.assertCanAccess(factoryId, order.getCreatedBy());
    }

    private BusinessException missingReference() {
        return new BusinessException(404, ErrorMessages.text("oss.readNotFound"));
    }
}
