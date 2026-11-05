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

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One future cash flow of a finance contract as of a date (STEP L23).
 *
 * <p>The common layer returns the contract cash flows in a contract-type
 * independent shape so that ALM (a separate plugin) can consume them without
 * referencing the loan or lease layer. Amounts are positive when money flows to
 * the lessor / lender and are kept in the contract currency.
 */
public final class FinanceCashFlow {

    public static final String FLOW_PRINCIPAL = "PRINCIPAL";
    public static final String FLOW_INTEREST = "INTEREST";
    public static final String FLOW_TAX = "TAX";
    public static final String FLOW_COMPONENT = "COMPONENT";
    public static final String FLOW_RESIDUAL = "RESIDUAL";
    public static final String FLOW_FEE = "FEE";
    public static final String FLOW_DAMAGES = "DAMAGES";
    public static final String FLOW_ADVANCE = "ADVANCE";
    public static final String FLOW_DEPOSIT = "DEPOSIT";

    public static final String CERTAINTY_BILLED = "BILLED";
    public static final String CERTAINTY_SCHEDULED = "SCHEDULED";
    public static final String CERTAINTY_ASSUMED = "ASSUMED";

    public static final String RATE_FIXED = "FIXED";
    public static final String RATE_FLOATING = "FLOATING";

    private String financeContractId;
    private String contractTypeId;
    private Timestamp flowDate;
    private String flowType;
    private BigDecimal amount;
    private String currencyUomId;
    private String certainty;
    private String rateType;
    private Timestamp periodFromDate;
    private Timestamp periodThruDate;
    private BigDecimal outstandingPrincipalBefore;
    private String sourceRef;
    private String benchmarkId;
    private BigDecimal spread;
    private Timestamp nextRepricingDate;

    public FinanceCashFlow() {
    }

    public FinanceCashFlow(String financeContractId, String contractTypeId, Timestamp flowDate, String flowType,
            BigDecimal amount, String currencyUomId, String certainty) {
        this.financeContractId = financeContractId;
        this.contractTypeId = contractTypeId;
        this.flowDate = flowDate;
        this.flowType = flowType;
        this.amount = amount;
        this.currencyUomId = currencyUomId;
        this.certainty = certainty;
        this.rateType = RATE_FIXED;
    }

    public String getFinanceContractId() {
        return financeContractId;
    }

    public void setFinanceContractId(String financeContractId) {
        this.financeContractId = financeContractId;
    }

    public String getContractTypeId() {
        return contractTypeId;
    }

    public void setContractTypeId(String contractTypeId) {
        this.contractTypeId = contractTypeId;
    }

    public Timestamp getFlowDate() {
        return flowDate;
    }

    public void setFlowDate(Timestamp flowDate) {
        this.flowDate = flowDate;
    }

    public String getFlowType() {
        return flowType;
    }

    public void setFlowType(String flowType) {
        this.flowType = flowType;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public String getCurrencyUomId() {
        return currencyUomId;
    }

    public void setCurrencyUomId(String currencyUomId) {
        this.currencyUomId = currencyUomId;
    }

    public String getCertainty() {
        return certainty;
    }

    public void setCertainty(String certainty) {
        this.certainty = certainty;
    }

    public String getRateType() {
        return rateType;
    }

    public void setRateType(String rateType) {
        this.rateType = rateType;
    }

    public Timestamp getPeriodFromDate() {
        return periodFromDate;
    }

    public void setPeriodFromDate(Timestamp periodFromDate) {
        this.periodFromDate = periodFromDate;
    }

    public Timestamp getPeriodThruDate() {
        return periodThruDate;
    }

    public void setPeriodThruDate(Timestamp periodThruDate) {
        this.periodThruDate = periodThruDate;
    }

    public BigDecimal getOutstandingPrincipalBefore() {
        return outstandingPrincipalBefore;
    }

    public void setOutstandingPrincipalBefore(BigDecimal outstandingPrincipalBefore) {
        this.outstandingPrincipalBefore = outstandingPrincipalBefore;
    }

    public String getSourceRef() {
        return sourceRef;
    }

    public void setSourceRef(String sourceRef) {
        this.sourceRef = sourceRef;
    }

    public String getBenchmarkId() {
        return benchmarkId;
    }

    public void setBenchmarkId(String benchmarkId) {
        this.benchmarkId = benchmarkId;
    }

    public BigDecimal getSpread() {
        return spread;
    }

    public void setSpread(BigDecimal spread) {
        this.spread = spread;
    }

    public Timestamp getNextRepricingDate() {
        return nextRepricingDate;
    }

    public void setNextRepricingDate(Timestamp nextRepricingDate) {
        this.nextRepricingDate = nextRepricingDate;
    }

    /** Map form used by the inquiry service and by ALM snapshots. */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("financeContractId", financeContractId);
        map.put("contractTypeId", contractTypeId);
        map.put("flowDate", flowDate);
        map.put("flowType", flowType);
        map.put("amount", amount);
        map.put("currencyUomId", currencyUomId);
        map.put("certainty", certainty);
        map.put("rateType", rateType);
        map.put("periodFromDate", periodFromDate);
        map.put("periodThruDate", periodThruDate);
        map.put("outstandingPrincipalBefore", outstandingPrincipalBefore);
        map.put("sourceRef", sourceRef);
        map.put("benchmarkId", benchmarkId);
        map.put("spread", spread);
        map.put("nextRepricingDate", nextRepricingDate);
        return map;
    }
}
