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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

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
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * STEP L19e: master (fleet) agreements ({@code SPEC_LEASE.md} 21.10).
 *
 * <ul>
 * <li>A master agreement has its own common ledger row (contract type {@code LEASE_MASTER}, principal 0,
 *     no contract adapter: the common batches skip it). The individual leases (one per vehicle) keep the
 *     normal application / underwriting / quote / agreement flow and billing; their common ledger rows get
 *     the master row as parent ({@code FinanceContract.parentFinanceContractId}).</li>
 * <li>An application names the master ({@code LeaseApplication.leaseMasterAgreementId}); the master's terms
 *     are the defaults of the quote (before the product defaults); the agreement creation links the
 *     contract. Existing leases of the same lessee can be attached later.</li>
 * <li>The summary lists the individual leases with their vehicle and collection status, and the totals.</li>
 * </ul>
 */
public final class LeaseMasterServices {

    private static final String MODULE = LeaseMasterServices.class.getName();
    private static final String RESOURCE = "FinanceUiLabels";

    public static final String CONTRACT_TYPE = "LEASE_MASTER";
    public static final String STATUS_ACTIVE = "LSMA_ACTIVE";
    public static final String STATUS_CLOSED = "LSMA_CLOSED";

    private LeaseMasterServices() {
    }

    private static Map<String, Object> error(String key, Map<String, ? extends Object> args, Locale locale) {
        return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, key, args, locale));
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    public static GenericValue findMaster(Delegator delegator, String leaseMasterAgreementId) throws GenericEntityException {
        if (UtilValidate.isEmpty(leaseMasterAgreementId)) {
            return null;
        }
        return EntityQuery.use(delegator).from("LeaseMasterAgreement")
                .where("leaseMasterAgreementId", leaseMasterAgreementId).cache(false).queryOne();
    }

    /**
     * Error label key when an individual lease of {@code lesseePartyId} / {@code currencyUomId} cannot be made
     * under the master (missing, closed, other lessee or currency); null when it can.
     */
    public static String checkMasterFor(GenericValue master, String lesseePartyId, String currencyUomId) {
        if (master == null) {
            return "FinanceLeaseMasterNotFound";
        }
        if (!STATUS_ACTIVE.equals(master.getString("statusId"))) {
            return "FinanceLeaseMasterClosed";
        }
        if (!master.getString("lesseePartyId").equals(lesseePartyId)
                || (UtilValidate.isNotEmpty(currencyUomId) && !currencyUomId.equals(master.getString("currencyUomId")))) {
            return "FinanceLeaseMasterMismatch";
        }
        return null;
    }

    /** Link the common ledger row of an individual lease to the master (parent). */
    public static void link(Delegator delegator, GenericValue master, String financeContractId) throws GenericEntityException {
        GenericValue contract = EntityQuery.use(delegator).from("FinanceContract")
                .where("financeContractId", financeContractId).cache(false).queryOne();
        contract.set("parentFinanceContractId", master.getString("financeContractId"));
        contract.store();
    }

    /** Individual lease agreements of a master (by the parent of their common ledger rows). */
    public static List<GenericValue> children(Delegator delegator, GenericValue master) throws GenericEntityException {
        List<GenericValue> result = new ArrayList<>();
        for (GenericValue contract : EntityQuery.use(delegator).from("FinanceContract")
                .where("parentFinanceContractId", master.getString("financeContractId")).orderBy("financeContractId")
                .cache(false).queryList()) {
            GenericValue agreement = EntityQuery.use(delegator).from("LeaseAgreement")
                    .where("financeContractId", contract.getString("financeContractId")).cache(false).queryFirst();
            if (agreement != null) {
                result.add(agreement);
            }
        }
        return result;
    }

    // ------------------------------------------------------------------
    // Services
    // ------------------------------------------------------------------

    public static Map<String, Object> createLeaseMasterAgreement(DispatchContext dctx, Map<String, Object> context) {
        Delegator delegator = dctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String lesseePartyId = (String) context.get("lesseePartyId");
        String productId = (String) context.get("productId");
        String organizationPartyId = UtilValidate.isNotEmpty((String) context.get("organizationPartyId"))
                ? (String) context.get("organizationPartyId") : "Company";
        try {
            if (EntityQuery.use(delegator).from("Party").where("partyId", lesseePartyId).queryOne() == null) {
                return error("FinanceRecordNotFound", UtilMisc.toMap("entityName", "Party", "id", lesseePartyId), locale);
            }
            GenericValue terms = LeaseProductHelper.findLeaseProduct(delegator, productId);
            GenericValue product = EntityQuery.use(delegator).from("FinancialProduct").where("productId", productId).queryOne();
            if (terms == null || product == null) {
                return error("FinanceLeaseMasterProductInvalid", UtilMisc.toMap("productId", productId), locale);
            }
            String settlement = (String) context.get("residualSettlementEnumId");
            if (UtilValidate.isNotEmpty(settlement) && EntityQuery.use(delegator).from("Enumeration")
                    .where("enumId", settlement, "enumTypeId", "LEASE_RESID_SETTLE").cache().queryCount() == 0) {
                return error("FinanceLeaseEnumInvalid", UtilMisc.toMap("field", "residualSettlementEnumId", "value", settlement), locale);
            }
            String currency = UtilValidate.isNotEmpty((String) context.get("currencyUomId"))
                    ? (String) context.get("currencyUomId") : product.getString("currencyUomId");
            java.sql.Timestamp agreementDate = context.get("agreementDate") != null
                    ? UtilDateTime.getDayStart((java.sql.Timestamp) context.get("agreementDate"))
                    : UtilDateTime.getDayStart(UtilDateTime.nowTimestamp());
            String financeContractId = FinanceContractHelper.createContract(delegator, CONTRACT_TYPE, lesseePartyId,
                    organizationPartyId, productId, currency, BigDecimal.ZERO, agreementDate, FinanceContractHelper.STATUS_ACTIVE);
            // No contract adapter for LEASE_MASTER: register the lessee and the lessor here (STEP L10a roles).
            for (String[] party : new String[][] {{lesseePartyId, "FIN_LESSEE"}, {organizationPartyId, "FIN_LESSOR"}}) {
                GenericValue row = delegator.makeValue("FinanceContractParty");
                row.set("financeContractId", financeContractId);
                row.set("partyId", party[0]);
                row.set("roleTypeId", party[1]);
                row.set("fromDate", agreementDate);
                row.set("shareRate", BigDecimal.ONE);
                row.set("isPrimary", "Y");
                row.set("createdDate", UtilDateTime.nowTimestamp());
                row.create();
            }
            String id = delegator.getNextSeqId("LeaseMasterAgreement");
            GenericValue master = delegator.makeValue("LeaseMasterAgreement");
            master.set("leaseMasterAgreementId", id);
            master.set("financeContractId", financeContractId);
            master.set("masterTypeEnumId", "LSMA_FLEET");
            master.set("statusId", STATUS_ACTIVE);
            master.set("organizationPartyId", organizationPartyId);
            master.set("lesseePartyId", lesseePartyId);
            master.set("productId", productId);
            master.set("currencyUomId", currency);
            master.set("agreementDate", agreementDate);
            master.set("description", context.get("description"));
            master.set("calcInterestRate", context.get("calcInterestRate"));
            master.set("residualSettlementEnumId", UtilValidate.isEmpty(settlement) ? null : settlement);
            master.set("mileageLimitPerMonth", context.get("mileageLimitPerMonth"));
            master.set("excessMileageRate", context.get("excessMileageRate"));
            master.set("createdDate", UtilDateTime.nowTimestamp());
            master.create();
            Map<String, Object> result = ServiceUtil.returnSuccess();
            result.put("leaseMasterAgreementId", id);
            result.put("financeContractId", financeContractId);
            return result;
        } catch (GenericEntityException e) {
            Debug.logError(e, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /** Close a master: no new individual leases; the existing ones continue. */
    public static Map<String, Object> closeLeaseMasterAgreement(DispatchContext dctx, Map<String, Object> context) {
        Delegator delegator = dctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String id = (String) context.get("leaseMasterAgreementId");
        try {
            GenericValue master = findMaster(delegator, id);
            if (master == null) {
                return error("FinanceLeaseMasterNotFound", UtilMisc.toMap("leaseMasterAgreementId", id), locale);
            }
            if (!STATUS_ACTIVE.equals(master.getString("statusId"))) {
                return error("FinanceLeaseMasterClosed", UtilMisc.toMap("leaseMasterAgreementId", id), locale);
            }
            master.set("statusId", STATUS_CLOSED);
            master.set("closedDate", UtilDateTime.nowTimestamp());
            master.store();
            FinanceContractHelper.updateStatus(delegator, master.getString("financeContractId"), FinanceContractHelper.STATUS_COMPLETED);
            return ServiceUtil.returnSuccess();
        } catch (GenericEntityException e) {
            Debug.logError(e, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /** Attach an existing lease agreement (same lessee and currency, not cancelled / completed) to an active master. */
    public static Map<String, Object> attachLeaseToMaster(DispatchContext dctx, Map<String, Object> context) {
        Delegator delegator = dctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String id = (String) context.get("leaseMasterAgreementId");
        String leaseAgreementId = (String) context.get("leaseAgreementId");
        try {
            GenericValue master = findMaster(delegator, id);
            GenericValue agreement = EntityQuery.use(delegator).from("LeaseAgreement")
                    .where("leaseAgreementId", leaseAgreementId).cache(false).queryOne();
            if (agreement == null) {
                return error("FinanceRecordNotFound", UtilMisc.toMap("entityName", "LeaseAgreement", "id", leaseAgreementId), locale);
            }
            String status = agreement.getString("statusId");
            if ("LEASEAGR_CANCELLED".equals(status) || "LEASEAGR_COMPLETED".equals(status)) {
                return error("FinanceLeaseMasterAgreementClosed", UtilMisc.toMap("leaseAgreementId", leaseAgreementId), locale);
            }
            String invalid = checkMasterFor(master, agreement.getString("lesseePartyId"), agreement.getString("currencyUomId"));
            if (invalid != null) {
                return error(invalid, UtilMisc.toMap("leaseMasterAgreementId", id), locale);
            }
            FinanceContractHelper.lock(delegator, agreement.getString("financeContractId"));
            link(delegator, master, agreement.getString("financeContractId"));
            return ServiceUtil.returnSuccess();
        } catch (GenericEntityException e) {
            Debug.logError(e, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /**
     * The individual leases of a master with their vehicle and collection status, and the totals
     * (counts, monthly lease amount of the open leases, billed, unpaid, outstanding principal).
     */
    public static Map<String, Object> getLeaseMasterAgreementSummary(DispatchContext dctx, Map<String, Object> context) {
        Delegator delegator = dctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String id = (String) context.get("leaseMasterAgreementId");
        try {
            GenericValue master = findMaster(delegator, id);
            if (master == null) {
                return error("FinanceLeaseMasterNotFound", UtilMisc.toMap("leaseMasterAgreementId", id), locale);
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            long open = 0;
            BigDecimal monthly = BigDecimal.ZERO;
            BigDecimal billed = BigDecimal.ZERO;
            BigDecimal unpaid = BigDecimal.ZERO;
            BigDecimal outstanding = BigDecimal.ZERO;
            BigDecimal cost = BigDecimal.ZERO;
            for (GenericValue agreement : children(delegator, master)) {
                Map<String, Object> row = new HashMap<>();
                for (String f : UtilMisc.toList("leaseAgreementId", "statusId", "productId", "acquisitionCost", "termMonths",
                        "monthlyLeaseAmount", "leaseStartDate", "leaseEndDate", "residualSettlementEnumId", "mileageLimitPerMonth")) {
                    row.put(f, agreement.get(f));
                }
                List<String> names = new ArrayList<>();
                List<String> registrations = new ArrayList<>();
                java.sql.Timestamp nextInspection = null;
                for (GenericValue asset : EntityQuery.use(delegator).from("LeaseAgreementAsset")
                        .where("leaseAgreementId", agreement.getString("leaseAgreementId")).orderBy("assetSeqId").queryList()) {
                    names.add(asset.getString("assetName"));
                    GenericValue reg = LeaseVehicleServices.latestRegistration(delegator, asset.getString("fixedAssetId"));
                    if (reg != null) {
                        if (UtilValidate.isNotEmpty(reg.getString("registrationNumber"))) {
                            registrations.add(reg.getString("registrationNumber"));
                        }
                        java.sql.Timestamp thru = reg.getTimestamp("thruDate");
                        if (thru != null && (nextInspection == null || thru.before(nextInspection))) {
                            nextInspection = thru;
                        }
                    }
                }
                row.put("assetNames", String.join(", ", names));
                row.put("registrationNumbers", String.join(", ", registrations));
                row.put("inspectionThruDate", nextInspection);
                Map<String, Object> balance = LeaseAccountingServices.computeBalance(delegator, agreement);
                row.put("billedAmount", balance.get("billedAmount"));
                row.put("unpaidBilledAmount", balance.get("unpaidBilledAmount"));
                row.put("outstandingPrincipal", balance.get("outstandingPrincipal"));
                rows.add(row);
                String status = agreement.getString("statusId");
                boolean isOpen = "LEASEAGR_CONTRACTED".equals(status) || "LEASEAGR_ACTIVE".equals(status)
                        || LeaseTerminationServices.isCollectible(agreement);
                if (isOpen) {
                    open++;
                    if ("LEASEAGR_ACTIVE".equals(status) || "LEASEAGR_CONTRACTED".equals(status)) {
                        monthly = monthly.add(nz(agreement.getBigDecimal("monthlyLeaseAmount")));
                    }
                    cost = cost.add(nz(agreement.getBigDecimal("acquisitionCost")));
                }
                billed = billed.add(nz((BigDecimal) balance.get("billedAmount")));
                unpaid = unpaid.add(nz((BigDecimal) balance.get("unpaidBilledAmount")));
                outstanding = outstanding.add(nz((BigDecimal) balance.get("outstandingPrincipal")));
            }
            Map<String, Object> result = ServiceUtil.returnSuccess();
            result.put("agreements", rows);
            result.put("agreementCount", (long) rows.size());
            result.put("openAgreementCount", open);
            result.put("openAcquisitionCost", cost);
            result.put("monthlyLeaseAmount", monthly);
            result.put("billedAmount", billed);
            result.put("unpaidBilledAmount", unpaid);
            result.put("outstandingPrincipal", outstanding);
            return result;
        } catch (GenericEntityException e) {
            Debug.logError(e, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }
}
