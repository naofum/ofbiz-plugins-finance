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

package org.apache.ofbiz.finance.common;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * Common entry point of the future cash flow projection (STEP L23).
 *
 * <p>ALM uses only this class (and the service defined here) to read the
 * projected cash flows of loans and leases. The loan / lease specific work is
 * delegated to the {@link FinanceContractAdapter} registered for the contract
 * type, so this layer never imports the loan or lease layer.
 */
public final class FinanceCashFlowProvider {

    private FinanceCashFlowProvider() {
    }

    /** Future cash flows of one contract as of the date (empty when unknown / not collectible). */
    public static List<FinanceCashFlow> projectCashFlows(Delegator delegator, String financeContractId,
            Timestamp asOfDate) throws GenericEntityException {
        List<FinanceCashFlow> result = new ArrayList<>();
        if (UtilValidate.isEmpty(financeContractId)) {
            return result;
        }
        Timestamp asOf = asOfDate == null ? UtilDateTime.nowTimestamp() : asOfDate;
        GenericValue contract = EntityQuery.use(delegator).from("FinanceContract")
                .where("financeContractId", financeContractId).cache(false).queryOne();
        if (contract == null) {
            return result;
        }
        if (!"FINCTR_ACTIVE".equals(contract.getString("statusId"))) {
            return result;
        }
        FinanceContractAdapter adapter = FinanceContractAdapters.forType(contract.getString("contractTypeId"));
        if (adapter == null) {
            return result;
        }
        GenericValue agreement = adapter.findAgreement(delegator, financeContractId);
        if (agreement == null || !adapter.isActive(agreement)) {
            return result;
        }
        for (FinanceCashFlow flow : adapter.projectCashFlows(delegator, agreement, asOf)) {
            if (flow.getAmount() != null && flow.getAmount().signum() != 0) {
                result.add(flow);
            }
        }
        result.sort((a, b) -> {
            if (a.getFlowDate() == null || b.getFlowDate() == null) {
                return a.getFlowDate() == null ? (b.getFlowDate() == null ? 0 : 1) : -1;
            }
            int cmp = a.getFlowDate().compareTo(b.getFlowDate());
            if (cmp != 0) {
                return cmp;
            }
            return String.valueOf(a.getFlowType()).compareTo(String.valueOf(b.getFlowType()));
        });
        return result;
    }

    /**
     * Contracts with future cash flows as of the date: common ledger rows in
     * FINCTR_ACTIVE, optionally filtered by organization and contract type.
     */
    public static List<String> contractsWithCashFlows(Delegator delegator, String organizationPartyId,
            String contractTypeId, Timestamp asOfDate) throws GenericEntityException {
        Set<String> ids = new LinkedHashSet<>();
        for (GenericValue contract : EntityQuery.use(delegator).from("FinanceContract")
                .where("statusId", "FINCTR_ACTIVE").orderBy("financeContractId").cache(false).queryList()) {
            String type = contract.getString("contractTypeId");
            if (UtilValidate.isNotEmpty(contractTypeId) && !contractTypeId.equals(type)) {
                continue;
            }
            FinanceContractAdapter adapter = FinanceContractAdapters.forType(type);
            if (adapter == null) {
                continue;
            }
            GenericValue agreement = adapter.findAgreement(delegator, contract.getString("financeContractId"));
            if (agreement == null || !adapter.isActive(agreement)) {
                continue;
            }
            if (UtilValidate.isNotEmpty(organizationPartyId)) {
                String contractOrganization = adapter.getOrganizationPartyId(delegator, agreement);
                if (UtilValidate.isNotEmpty(contractOrganization)
                        && !organizationPartyId.equals(contractOrganization)) {
                    continue;
                }
            }
            ids.add(contract.getString("financeContractId"));
        }
        return new ArrayList<>(ids);
    }

    /** Inquiry service used by ALM and by the finance tests. */
    public static Map<String, Object> getFinanceContractCashFlows(DispatchContext dctx, Map<String, Object> context) {
        String financeContractId = (String) context.get("financeContractId");
        Timestamp asOfDate = (Timestamp) context.get("asOfDate");
        try {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (FinanceCashFlow flow : projectCashFlows(dctx.getDelegator(), financeContractId, asOfDate)) {
                rows.add(flow.toMap());
            }
            Map<String, Object> result = ServiceUtil.returnSuccess();
            result.put("financeContractId", financeContractId);
            result.put("cashFlows", rows);
            return result;
        } catch (GenericEntityException e) {
            return ServiceUtil.returnError(e.getMessage());
        }
    }
}
