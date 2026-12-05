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
import java.sql.Timestamp;
import java.util.HashMap;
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
import org.apache.ofbiz.finance.common.FinanceContractHelper;
import org.apache.ofbiz.finance.common.FinanceGlHelper;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.GenericServiceException;
import org.apache.ofbiz.service.LocalDispatcher;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * STEP L19f: insurance proceeds of a total loss ({@code SPEC_LEASE.md} 21.11).
 *
 * <p>The total loss itself is an early termination (STEP L14, {@code terminationTypeEnumId=LSTT_TOTAL_LOSS}):
 * the damages are billed to the lessee and the assets are disposed as a total loss at the termination date.
 * The insurance proceeds are received from the insurer (core {@code CUSTOMER_PAYMENT}: Dr cash / Cr unapplied
 * receipts), applied to the unpaid lease invoices oldest first (the damages included; Dr unapplied / Cr
 * accounts receivable); what is left is refunded to the lessee (core {@code CUSTOMER_REFUND} with the unapplied
 * receipts account: Dr unapplied / Cr cash). A shortfall stays as the lessee's unpaid damages.
 */
public final class LeaseInsuranceServices {

    private static final String MODULE = LeaseInsuranceServices.class.getName();
    private static final String RESOURCE = "FinanceUiLabels";

    private LeaseInsuranceServices() {
    }

    private static Map<String, Object> error(String key, Map<String, ? extends Object> args, Locale locale) {
        return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, key, args, locale));
    }

    private static void check(Map<String, Object> result) throws GenericServiceException {
        if (ServiceUtil.isError(result) || ServiceUtil.isFailure(result)) {
            throw new GenericServiceException(ServiceUtil.getErrorMessage(result));
        }
    }

    private static GenericValue findAgreement(Delegator delegator, String leaseAgreementId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("LeaseAgreement").where("leaseAgreementId", leaseAgreementId)
                .cache(false).queryOne();
    }

    public static Map<String, Object> receiveLeaseInsuranceProceeds(DispatchContext dctx, Map<String, Object> context) {
        Delegator delegator = dctx.getDelegator();
        LocalDispatcher dispatcher = dctx.getDispatcher();
        GenericValue userLogin = (GenericValue) context.get("userLogin");
        Locale locale = (Locale) context.get("locale");
        String leaseAgreementId = (String) context.get("leaseAgreementId");
        BigDecimal amount = (BigDecimal) context.get("amount");
        Timestamp receiptDate = UtilDateTime.getDayStart(context.get("receiptDate") != null
                ? (Timestamp) context.get("receiptDate") : UtilDateTime.nowTimestamp());
        String paymentMethodTypeId = UtilValidate.isNotEmpty((String) context.get("paymentMethodTypeId"))
                ? (String) context.get("paymentMethodTypeId") : "EFT_ACCOUNT";
        try {
            GenericValue agreement = findAgreement(delegator, leaseAgreementId);
            if (agreement == null) {
                return error("FinanceRecordNotFound", UtilMisc.toMap("entityName", "LeaseAgreement", "id", leaseAgreementId), locale);
            }
            FinanceContractHelper.lock(delegator, agreement.getString("financeContractId"));
            agreement = findAgreement(delegator, leaseAgreementId);
            GenericValue termination = LeaseTerminationServices.findTermination(delegator, leaseAgreementId);
            if (!LeaseTerminationServices.isTerminated(agreement) || termination == null
                    || !LeaseTerminationServices.TYPE_TOTAL_LOSS.equals(termination.getString("terminationTypeEnumId"))) {
                return error("FinanceLeaseInsuranceRequiresTotalLoss", UtilMisc.toMap("leaseAgreementId", leaseAgreementId), locale);
            }
            if (amount == null || amount.signum() <= 0) {
                return error("FinancePaymentAmountInvalid", UtilMisc.toMap(), locale);
            }
            String insurer = UtilValidate.isNotEmpty((String) context.get("insurerPartyId"))
                    ? (String) context.get("insurerPartyId") : termination.getString("insurerPartyId");
            if (UtilValidate.isEmpty(insurer)
                    || EntityQuery.use(delegator).from("Party").where("partyId", insurer).queryOne() == null) {
                return error("FinanceLeaseInsurerRequired", UtilMisc.toMap("insurerPartyId", insurer), locale);
            }
            String organizationPartyId = agreement.getString("organizationPartyId");
            String currency = agreement.getString("currencyUomId");

            // 1. Proceeds from the insurer.
            Map<String, Object> payInput = new HashMap<>();
            payInput.put("paymentTypeId", "CUSTOMER_PAYMENT");
            payInput.put("partyIdFrom", insurer);
            payInput.put("partyIdTo", organizationPartyId);
            payInput.put("statusId", "PMNT_RECEIVED");
            payInput.put("paymentMethodTypeId", paymentMethodTypeId);
            payInput.put("amount", amount);
            payInput.put("currencyUomId", currency);
            payInput.put("effectiveDate", receiptDate);
            payInput.put("comments", "Insurance proceeds (total loss) " + leaseAgreementId);
            payInput.put("userLogin", userLogin);
            Map<String, Object> pay = dispatcher.runSync("createPayment", payInput);
            check(pay);
            String paymentId = (String) pay.get("paymentId");

            // 2. Applied to the unpaid lease invoices oldest first (installments, damages, charges).
            BigDecimal remaining = amount;
            for (GenericValue invoice : LeaseAccountingServices.openInvoices(delegator, agreement)) {
                if (remaining.signum() <= 0) {
                    break;
                }
                BigDecimal apply = remaining.min(InvoiceWorker.getInvoiceNotApplied(invoice));
                if (apply.signum() <= 0) {
                    continue;
                }
                check(dispatcher.runSync("createPaymentApplication", UtilMisc.toMap("paymentId", paymentId,
                        "invoiceId", invoice.getString("invoiceId"), "amountApplied", apply, "userLogin", userLogin)));
                remaining = remaining.subtract(apply);
            }
            FinanceGlHelper.postUnposted(delegator, dispatcher, "paymentId", paymentId, userLogin);
            BigDecimal applied = amount.subtract(remaining);

            // 3. The rest is paid to the lessee.
            String refundPaymentId = null;
            if (remaining.signum() > 0) {
                String unapplied = FinanceGlHelper.findGlAccountId(delegator, organizationPartyId, "ACCREC_UNAPPLIED");
                if (unapplied == null) {
                    throw new GenericServiceException("No GL account of type ACCREC_UNAPPLIED is configured for " + organizationPartyId);
                }
                Map<String, Object> refundInput = new HashMap<>();
                refundInput.put("paymentTypeId", "CUSTOMER_REFUND");
                refundInput.put("partyIdFrom", organizationPartyId);
                refundInput.put("partyIdTo", agreement.getString("lesseePartyId"));
                refundInput.put("statusId", "PMNT_SENT");
                refundInput.put("paymentMethodTypeId", UtilValidate.isNotEmpty((String) context.get("refundPaymentMethodTypeId"))
                        ? context.get("refundPaymentMethodTypeId") : "EFT_ACCOUNT");
                refundInput.put("amount", remaining);
                refundInput.put("currencyUomId", currency);
                refundInput.put("effectiveDate", receiptDate);
                refundInput.put("overrideGlAccountId", unapplied);
                refundInput.put("comments", "Insurance proceeds paid to the lessee (total loss) " + leaseAgreementId);
                refundInput.put("userLogin", userLogin);
                Map<String, Object> refund = dispatcher.runSync("createPayment", refundInput);
                check(refund);
                refundPaymentId = (String) refund.get("paymentId");
                // The refund uses the insurance payment (payment-to-payment application, no GL in the core).
                check(dispatcher.runSync("createPaymentApplication", UtilMisc.toMap("paymentId", refundPaymentId,
                        "toPaymentId", paymentId, "amountApplied", remaining, "userLogin", userLogin)));
                FinanceGlHelper.postUnposted(delegator, dispatcher, "paymentId", refundPaymentId, userLogin);
            }

            String claimId = delegator.getNextSeqId("LeaseInsuranceClaim");
            GenericValue claim = delegator.makeValue("LeaseInsuranceClaim");
            claim.set("leaseInsuranceClaimId", claimId);
            claim.set("leaseAgreementId", leaseAgreementId);
            claim.set("insurerPartyId", insurer);
            claim.set("receiptDate", receiptDate);
            claim.set("amount", amount);
            claim.set("currencyUomId", currency);
            claim.set("paymentId", paymentId);
            claim.set("appliedAmount", applied);
            claim.set("refundAmount", remaining);
            claim.set("refundPaymentId", refundPaymentId);
            claim.set("comments", context.get("comments"));
            claim.set("createdByUserLogin", userLogin == null ? null : userLogin.getString("userLoginId"));
            claim.set("createdDate", UtilDateTime.nowTimestamp());
            claim.create();

            // 4. Complete the lease when everything is settled (the assets were disposed at the termination).
            GenericValue fresh = findAgreement(delegator, leaseAgreementId);
            boolean completed = LeaseExpiryServices.tryComplete(dctx, fresh, receiptDate, userLogin, locale) == null;
            Map<String, Object> result = ServiceUtil.returnSuccess();
            result.put("leaseInsuranceClaimId", claimId);
            result.put("paymentId", paymentId);
            result.put("appliedAmount", applied);
            result.put("refundAmount", remaining);
            result.put("refundPaymentId", refundPaymentId);
            result.put("agreementCompleted", completed);
            return result;
        } catch (GenericEntityException | GenericServiceException e) {
            Debug.logError(e, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }
}
