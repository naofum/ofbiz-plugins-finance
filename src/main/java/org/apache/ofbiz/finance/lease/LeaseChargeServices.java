/*******************************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 *******************************************************************************/

package org.apache.ofbiz.finance.lease;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.ofbiz.accounting.invoice.InvoiceWorker;
import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilProperties;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.entity.util.EntityUtilProperties;
import org.apache.ofbiz.finance.common.FinanceContractHelper;
import org.apache.ofbiz.finance.common.FinanceGlHelper;
import org.apache.ofbiz.finance.common.FinanceInterestCalculator;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.GenericServiceException;
import org.apache.ofbiz.service.LocalDispatcher;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * STEP L19b: ad-hoc charges outside the lease payment schedule ({@code SPEC_LEASE.md} 21):
 * restoration, excess mileage, residual settlement, expenses and fines paid for the lessee, other.
 *
 * <ul>
 * <li>One core SALES_INVOICE (READY) per charge: the charge item credits the account of the charge type
 *     ({@code LeaseChargeType.glAccountTypeId}: ancillary revenue 404300, or advances paid 129500 for a
 *     pass-through expense); a taxable charge adds the consumption tax at the rate of the charge date
 *     (core tax authority item, else the tax received account). The core debits accounts receivable.</li>
 * <li>The charge invoices are lease invoices: payments (oldest due first), advance lease payments
 *     (oldest first), deposit settlement, collection status, delinquency (not in the late fee base),
 *     cash flows and completion include them.</li>
 * <li>A returned asset can hold the completion until its charges are billed ({@code chargePendingFlag}).</li>
 * <li>An unpaid charge can be cancelled (the core cancellation reverses the invoice GL).</li>
 * </ul>
 */
public final class LeaseChargeServices {

    private static final String MODULE = LeaseChargeServices.class.getName();
    private static final String RESOURCE = "FinanceUiLabels";

    public static final String STATUS_BILLED = "LSCHG_BILLED";
    public static final String STATUS_CANCELLED = "LSCHG_CANCELLED";
    public static final String ITEM_CHARGE = "LEASE_CHARGE";
    public static final String TAX_TAXABLE = "LSTAX_TAXABLE";

    private LeaseChargeServices() {
    }

    private static Map<String, Object> error(String key, Map<String, ? extends Object> args, Locale locale) {
        return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, key, args, locale));
    }

    private static void check(Map<String, Object> result) throws GenericServiceException {
        if (ServiceUtil.isError(result) || ServiceUtil.isFailure(result)) {
            throw new GenericServiceException(ServiceUtil.getErrorMessage(result));
        }
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static GenericValue findAgreement(Delegator delegator, String leaseAgreementId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("LeaseAgreement").where("leaseAgreementId", leaseAgreementId)
                .cache(false).queryOne();
    }

    private static GenericValue lockAgreement(Delegator delegator, String leaseAgreementId) throws GenericEntityException {
        GenericValue agreement = findAgreement(delegator, leaseAgreementId);
        if (agreement == null) {
            return null;
        }
        FinanceContractHelper.lock(delegator, agreement.getString("financeContractId"));
        return findAgreement(delegator, leaseAgreementId);
    }

    private static boolean isSettled(GenericValue invoice) {
        String s = invoice.getString("statusId");
        return "INVOICE_PAID".equals(s) || "INVOICE_WRITEOFF".equals(s) || "INVOICE_CANCELLED".equals(s);
    }

    /** Billed (not cancelled) charges of an agreement, oldest due first. */
    public static List<GenericValue> billedCharges(Delegator delegator, String leaseAgreementId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("LeaseCharge")
                .where("leaseAgreementId", leaseAgreementId, "statusId", STATUS_BILLED)
                .orderBy("dueDate", "leaseChargeId").queryList();
    }

    /** Charge invoices as {@code [invoiceId, dueDate]} (for the lease invoice list). */
    public static List<Object[]> chargeInvoices(Delegator delegator, String leaseAgreementId) throws GenericEntityException {
        List<Object[]> result = new ArrayList<>();
        for (GenericValue c : billedCharges(delegator, leaseAgreementId)) {
            if (UtilValidate.isNotEmpty(c.getString("invoiceId"))) {
                result.add(new Object[] {c.getString("invoiceId"), c.getTimestamp("dueDate")});
            }
        }
        return result;
    }

    /** {@code true} when a returned asset still waits for its charges (the lease is not completed). */
    public static boolean hasPendingHold(Delegator delegator, String leaseAgreementId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("LeaseAgreementAsset")
                .where("leaseAgreementId", leaseAgreementId, "chargePendingFlag", "Y").queryCount() > 0;
    }

    private static BigDecimal applied(Delegator delegator, String invoiceId) throws GenericEntityException {
        BigDecimal applied = BigDecimal.ZERO;
        for (GenericValue app : EntityQuery.use(delegator).from("PaymentApplication").where("invoiceId", invoiceId)
                .cache(false).queryList()) {
            GenericValue payment = EntityQuery.use(delegator).from("Payment").where("paymentId", app.getString("paymentId"))
                    .cache(false).queryOne();
            if (payment != null && ("PMNT_RECEIVED".equals(payment.getString("statusId"))
                    || "PMNT_CONFIRMED".equals(payment.getString("statusId")))) {
                applied = applied.add(nz(app.getBigDecimal("amountApplied")));
            }
        }
        return applied;
    }

    // ------------------------------------------------------------------
    // Services
    // ------------------------------------------------------------------

    /**
     * Bill an ad-hoc charge (agreement ACTIVE, TERMINATED or SPLIT): one READY sales invoice, the charge
     * record, then the advance lease payments are applied. Clears the asset's charge hold when asked.
     */
    public static Map<String, Object> createLeaseCharge(DispatchContext dctx, Map<String, Object> context) {
        Delegator delegator = dctx.getDelegator();
        LocalDispatcher dispatcher = dctx.getDispatcher();
        GenericValue userLogin = (GenericValue) context.get("userLogin");
        Locale locale = (Locale) context.get("locale");
        String leaseAgreementId = (String) context.get("leaseAgreementId");
        String typeId = (String) context.get("leaseChargeTypeId");
        String assetSeqId = (String) context.get("assetSeqId");
        try {
            GenericValue agreement = lockAgreement(delegator, leaseAgreementId);
            if (agreement == null) {
                return error("FinanceRecordNotFound", UtilMisc.toMap("entityName", "LeaseAgreement", "id", leaseAgreementId), locale);
            }
            if (!LeaseTerminationServices.isCollectible(agreement)) {
                return error("FinanceLeaseChargeRequiresOpen", UtilMisc.toMap("leaseAgreementId", leaseAgreementId), locale);
            }
            GenericValue type = EntityQuery.use(delegator).from("LeaseChargeType").where("leaseChargeTypeId", typeId)
                    .cache().queryOne();
            if (type == null) {
                return error("FinanceRecordNotFound", UtilMisc.toMap("entityName", "LeaseChargeType", "id", typeId), locale);
            }
            if (UtilValidate.isNotEmpty(assetSeqId) && EntityQuery.use(delegator).from("LeaseAgreementAsset")
                    .where("leaseAgreementId", leaseAgreementId, "assetSeqId", assetSeqId).queryOne() == null) {
                return error("FinanceRecordNotFound", UtilMisc.toMap("entityName", "LeaseAgreementAsset", "id", assetSeqId), locale);
            }
            String currency = agreement.getString("currencyUomId");
            int scale = FinanceInterestCalculator.resolveScale(currency, delegator);
            RoundingMode mode = FinanceInterestCalculator.resolveRoundingMode(currency, delegator);
            BigDecimal quantity = (BigDecimal) context.get("quantity");
            BigDecimal unitPrice = (BigDecimal) context.get("unitPrice");
            BigDecimal amount = (BigDecimal) context.get("amount");
            if (amount == null && quantity != null && unitPrice != null) {
                amount = quantity.multiply(unitPrice).setScale(scale, mode);
            }
            if (amount == null || amount.signum() <= 0) {
                return error("FinanceLeaseChargeAmountInvalid", UtilMisc.toMap("amount", amount), locale);
            }
            amount = amount.setScale(scale, mode);
            String taxClass = UtilValidate.isNotEmpty((String) context.get("taxClassEnumId"))
                    ? (String) context.get("taxClassEnumId") : type.getString("defaultTaxClassEnumId");
            if (UtilValidate.isEmpty(taxClass) || EntityQuery.use(delegator).from("Enumeration")
                    .where("enumId", taxClass, "enumTypeId", "LEASE_TAX_CLASS").cache().queryCount() == 0) {
                return error("FinanceLeaseChargeTaxClassInvalid", UtilMisc.toMap("taxClassEnumId", taxClass), locale);
            }
            Timestamp chargeDate = UtilDateTime.getDayStart(context.get("chargeDate") != null
                    ? (Timestamp) context.get("chargeDate") : UtilDateTime.nowTimestamp());
            Timestamp dueDate = context.get("dueDate") != null ? UtilDateTime.getDayStart((Timestamp) context.get("dueDate"))
                    : UtilDateTime.adjustTimestamp(chargeDate, Calendar.DAY_OF_MONTH, Integer.parseInt(EntityUtilProperties
                            .getPropertyValue("finance", "lease.charge.due.days", "30", delegator).trim()));
            if (dueDate.before(chargeDate)) {
                return error("FinanceLeaseChargeDueDateInvalid", UtilMisc.toMap("dueDate", dueDate), locale);
            }

            // Consumption tax at the rate of the charge date (a supply of its own, not the lease payment).
            LeaseTaxHelper.TaxRate rate = TAX_TAXABLE.equals(taxClass)
                    ? LeaseTaxHelper.resolveRate(delegator, agreement.getString("productId"), chargeDate) : null;
            BigDecimal taxRate = rate == null ? BigDecimal.ZERO : rate.getRate();
            BigDecimal tax = amount.multiply(taxRate).setScale(scale, mode);

            String organizationPartyId = agreement.getString("organizationPartyId");
            String creditGl = FinanceGlHelper.findGlAccountId(delegator, organizationPartyId, type.getString("glAccountTypeId"));
            if (creditGl == null) {
                throw new GenericServiceException("No GL account of type " + type.getString("glAccountTypeId")
                        + " is configured for organization " + organizationPartyId);
            }
            String description = UtilValidate.isNotEmpty((String) context.get("description"))
                    ? (String) context.get("description") : type.getString("description");
            Map<String, Object> invInput = new HashMap<>();
            invInput.put("invoiceTypeId", "SALES_INVOICE");
            invInput.put("partyIdFrom", organizationPartyId);
            invInput.put("partyId", agreement.getString("lesseePartyId"));
            invInput.put("statusId", "INVOICE_IN_PROCESS");
            invInput.put("currencyUomId", currency);
            invInput.put("invoiceDate", chargeDate);
            invInput.put("dueDate", dueDate);
            invInput.put("description", "Lease charge " + leaseAgreementId + ": " + description);
            invInput.put("userLogin", userLogin);
            Map<String, Object> inv = dispatcher.runSync("createInvoice", invInput);
            check(inv);
            String invoiceId = (String) inv.get("invoiceId");
            Map<String, Object> item = new HashMap<>();
            item.put("invoiceId", invoiceId);
            item.put("invoiceItemTypeId", ITEM_CHARGE);
            item.put("quantity", BigDecimal.ONE);
            item.put("amount", amount);
            item.put("description", description);
            item.put("overrideGlAccountId", creditGl);
            item.put("userLogin", userLogin);
            check(dispatcher.runSync("createInvoiceItem", item));
            if (tax.signum() > 0) {
                Map<String, Object> taxItem = new HashMap<>();
                taxItem.put("invoiceId", invoiceId);
                taxItem.put("quantity", BigDecimal.ONE);
                taxItem.put("amount", tax);
                taxItem.put("description", "Consumption tax: " + description);
                taxItem.put("userLogin", userLogin);
                if (rate.hasAuthority()) {
                    taxItem.put("invoiceItemTypeId", LeaseAccountingServices.ITEM_CORE_SALES_TAX);
                    taxItem.put("taxAuthPartyId", rate.getTaxAuthPartyId());
                    taxItem.put("taxAuthGeoId", rate.getTaxAuthGeoId());
                    taxItem.put("taxAuthorityRateSeqId", rate.getTaxAuthorityRateSeqId());
                } else {
                    String taxGl = FinanceGlHelper.findGlAccountId(delegator, organizationPartyId, LeaseRevenueStrategy.GL_TAX_PAYABLE);
                    if (taxGl == null) {
                        throw new GenericServiceException("No GL account of type " + LeaseRevenueStrategy.GL_TAX_PAYABLE
                                + " is configured for organization " + organizationPartyId);
                    }
                    taxItem.put("invoiceItemTypeId", LeaseAccountingServices.ITEM_CONS_TAX);
                    taxItem.put("overrideGlAccountId", taxGl);
                }
                check(dispatcher.runSync("createInvoiceItem", taxItem));
            }

            String leaseChargeId = delegator.getNextSeqId("LeaseCharge");
            GenericValue charge = delegator.makeValue("LeaseCharge");
            charge.set("leaseChargeId", leaseChargeId);
            charge.set("leaseAgreementId", leaseAgreementId);
            charge.set("assetSeqId", UtilValidate.isEmpty(assetSeqId) ? null : assetSeqId);
            charge.set("leaseChargeTypeId", typeId);
            charge.set("statusId", STATUS_BILLED);
            charge.set("chargeDate", chargeDate);
            charge.set("dueDate", dueDate);
            charge.set("quantity", quantity);
            charge.set("unitPrice", unitPrice);
            charge.set("amount", amount);
            charge.set("taxClassEnumId", taxClass);
            charge.set("taxRate", taxRate);
            charge.set("taxAmount", tax);
            charge.set("totalAmount", amount.add(tax));
            charge.set("currencyUomId", currency);
            charge.set("invoiceId", invoiceId);
            charge.set("description", description);
            charge.set("createdByUserLogin", userLogin == null ? null : userLogin.getString("userLoginId"));
            charge.set("createdDate", UtilDateTime.nowTimestamp());
            charge.create();

            check(dispatcher.runSync("setInvoiceStatus", UtilMisc.toMap("invoiceId", invoiceId,
                    "statusId", "INVOICE_READY", "userLogin", userLogin)));
            FinanceGlHelper.postUnposted(delegator, dispatcher, "invoiceId", invoiceId, userLogin);
            // STEP L15c: advance lease payments are applied to the new invoice.
            LeaseAdvanceServices.applyAdvances(dctx, agreement, userLogin);

            boolean completed = false;
            if (UtilValidate.isNotEmpty(assetSeqId) && "Y".equals(context.get("releaseHold"))) {
                completed = releaseHold(dctx, agreement, assetSeqId, userLogin, locale);
            }
            Map<String, Object> result = ServiceUtil.returnSuccess();
            result.put("leaseChargeId", leaseChargeId);
            result.put("invoiceId", invoiceId);
            result.put("taxAmount", tax);
            result.put("totalAmount", amount.add(tax));
            result.put("agreementCompleted", completed);
            return result;
        } catch (GenericEntityException | GenericServiceException e) {
            Debug.logError(e, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /**
     * Cancel an unpaid charge (no payment application on its invoice): the core cancellation reverses the
     * invoice GL; the charge keeps its record with the reason.
     */
    public static Map<String, Object> cancelLeaseCharge(DispatchContext dctx, Map<String, Object> context) {
        Delegator delegator = dctx.getDelegator();
        LocalDispatcher dispatcher = dctx.getDispatcher();
        GenericValue userLogin = (GenericValue) context.get("userLogin");
        Locale locale = (Locale) context.get("locale");
        String leaseChargeId = (String) context.get("leaseChargeId");
        String reason = (String) context.get("reason");
        try {
            GenericValue charge = EntityQuery.use(delegator).from("LeaseCharge").where("leaseChargeId", leaseChargeId)
                    .cache(false).queryOne();
            if (charge == null) {
                return error("FinanceRecordNotFound", UtilMisc.toMap("entityName", "LeaseCharge", "id", leaseChargeId), locale);
            }
            if (UtilValidate.isEmpty(reason) || reason.trim().isEmpty()) {
                return error("FinanceReversalReasonRequired", UtilMisc.toMap(), locale);
            }
            GenericValue agreement = lockAgreement(delegator, charge.getString("leaseAgreementId"));
            charge.refresh();
            if (!STATUS_BILLED.equals(charge.getString("statusId"))) {
                return error("FinanceLeaseChargeNotBilled", UtilMisc.toMap("leaseChargeId", leaseChargeId), locale);
            }
            String invoiceId = charge.getString("invoiceId");
            if (EntityQuery.use(delegator).from("PaymentApplication").where("invoiceId", invoiceId).queryCount() > 0) {
                return error("FinanceLeaseChargeHasPayment", UtilMisc.toMap("leaseChargeId", leaseChargeId,
                        "invoiceId", invoiceId), locale);
            }
            check(dispatcher.runSync("setInvoiceStatus", UtilMisc.toMap("invoiceId", invoiceId,
                    "statusId", "INVOICE_CANCELLED", "userLogin", userLogin)));
            FinanceGlHelper.postUnposted(delegator, dispatcher, "invoiceId", invoiceId, userLogin);
            charge.set("statusId", STATUS_CANCELLED);
            charge.set("cancelReason", reason.trim());
            charge.set("cancelledDate", UtilDateTime.nowTimestamp());
            charge.set("cancelledByUserLogin", userLogin == null ? null : userLogin.getString("userLoginId"));
            charge.store();
            Map<String, Object> result = ServiceUtil.returnSuccess();
            result.put("leaseAgreementId", agreement.getString("leaseAgreementId"));
            return result;
        } catch (GenericEntityException | GenericServiceException e) {
            Debug.logError(e, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /**
     * Set (Y) or clear (N) the charge hold of an agreement asset. Clearing completes the lease when every
     * other condition holds (assets back, everything billed and settled, advances settled).
     */
    public static Map<String, Object> setLeaseChargeHold(DispatchContext dctx, Map<String, Object> context) {
        Delegator delegator = dctx.getDelegator();
        GenericValue userLogin = (GenericValue) context.get("userLogin");
        Locale locale = (Locale) context.get("locale");
        String leaseAgreementId = (String) context.get("leaseAgreementId");
        String assetSeqId = (String) context.get("assetSeqId");
        boolean hold = "Y".equals(context.get("chargePendingFlag"));
        try {
            GenericValue agreement = lockAgreement(delegator, leaseAgreementId);
            if (agreement == null) {
                return error("FinanceRecordNotFound", UtilMisc.toMap("entityName", "LeaseAgreement", "id", leaseAgreementId), locale);
            }
            if (!LeaseTerminationServices.isCollectible(agreement)) {
                return error("FinanceLeaseChargeRequiresOpen", UtilMisc.toMap("leaseAgreementId", leaseAgreementId), locale);
            }
            GenericValue asset = EntityQuery.use(delegator).from("LeaseAgreementAsset")
                    .where("leaseAgreementId", leaseAgreementId, "assetSeqId", assetSeqId).queryOne();
            if (asset == null) {
                return error("FinanceRecordNotFound", UtilMisc.toMap("entityName", "LeaseAgreementAsset", "id", assetSeqId), locale);
            }
            boolean completed = false;
            if (hold) {
                asset.set("chargePendingFlag", "Y");
                asset.store();
            } else {
                completed = releaseHold(dctx, agreement, assetSeqId, userLogin, locale);
            }
            Map<String, Object> result = ServiceUtil.returnSuccess();
            result.put("agreementCompleted", completed);
            return result;
        } catch (GenericEntityException | GenericServiceException e) {
            Debug.logError(e, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /** Clear the hold of an asset and complete the lease when possible; true when completed. */
    private static boolean releaseHold(DispatchContext dctx, GenericValue agreement, String assetSeqId,
            GenericValue userLogin, Locale locale) throws GenericEntityException, GenericServiceException {
        Delegator delegator = dctx.getDelegator();
        GenericValue asset = EntityQuery.use(delegator).from("LeaseAgreementAsset")
                .where("leaseAgreementId", agreement.getString("leaseAgreementId"), "assetSeqId", assetSeqId).queryOne();
        if (asset != null && "Y".equals(asset.getString("chargePendingFlag"))) {
            asset.set("chargePendingFlag", null);
            asset.store();
        }
        if (hasPendingHold(delegator, agreement.getString("leaseAgreementId")) || !allAssetsBack(delegator, agreement)) {
            return false;
        }
        GenericValue fresh = findAgreement(delegator, agreement.getString("leaseAgreementId"));
        return LeaseExpiryServices.tryComplete(dctx, fresh, UtilDateTime.nowTimestamp(), userLogin, locale) == null;
    }

    private static boolean allAssetsBack(Delegator delegator, GenericValue agreement) throws GenericEntityException {
        for (GenericValue a : EntityQuery.use(delegator).from("LeaseAgreementAsset")
                .where("leaseAgreementId", agreement.getString("leaseAgreementId")).queryList()) {
            String s = a.getString("assetStatusId");
            if (!LeaseExpiryServices.ASSET_RETURNED.equals(s) && !LeaseExpiryServices.ASSET_DISPOSED.equals(s)
                    && !LeaseExpiryServices.ASSET_TRANSFERRED.equals(s)) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // Collection status and delinquency
    // ------------------------------------------------------------------

    /** Billed / tax / applied (valid payments) of the billed charges. */
    public static Map<String, BigDecimal> balance(Delegator delegator, String leaseAgreementId) throws GenericEntityException {
        BigDecimal billed = BigDecimal.ZERO;
        BigDecimal tax = BigDecimal.ZERO;
        BigDecimal applied = BigDecimal.ZERO;
        for (GenericValue c : billedCharges(delegator, leaseAgreementId)) {
            billed = billed.add(nz(c.getBigDecimal("amount")));
            tax = tax.add(nz(c.getBigDecimal("taxAmount")));
            applied = applied.add(applied(delegator, c.getString("invoiceId")).min(nz(c.getBigDecimal("totalAmount"))));
        }
        Map<String, BigDecimal> result = new HashMap<>();
        result.put("billedChargeAmount", billed);
        result.put("billedChargeTaxAmount", tax);
        result.put("collectedChargeAmount", applied);
        return result;
    }

    /**
     * Overdue charge invoices as rows of the lease delinquency: the whole unpaid amount is in the component
     * bucket (part of the delinquent total, not of the late fee base).
     */
    public static List<Map<String, Object>> overdue(Delegator delegator, GenericValue agreement, Timestamp asOfDate)
            throws GenericEntityException {
        List<Map<String, Object>> rows = new ArrayList<>();
        long number = agreement.getLong("termMonths") + 2000L;               // after installments / re-lease / damages
        for (GenericValue c : billedCharges(delegator, agreement.getString("leaseAgreementId"))) {
            number++;
            Timestamp due = c.getTimestamp("dueDate");
            if (due == null || due.after(asOfDate)) {
                continue;
            }
            GenericValue invoice = EntityQuery.use(delegator).from("Invoice").where("invoiceId", c.getString("invoiceId"))
                    .cache(false).queryOne();
            if (invoice == null || isSettled(invoice)) {
                continue;
            }
            BigDecimal unpaid = nz(InvoiceWorker.getInvoiceNotApplied(invoice));
            if (unpaid.signum() <= 0) {
                continue;
            }
            rows.add(UtilMisc.toMap("installmentNumber", number, "dueDate", due, "invoiceId", c.getString("invoiceId"),
                    "unpaidAmount", unpaid, "principalAmount", BigDecimal.ZERO, "interestAmount", BigDecimal.ZERO,
                    "componentAmount", unpaid, "taxAmount", BigDecimal.ZERO, "leaseAmount", BigDecimal.ZERO));
        }
        return rows;
    }
}
