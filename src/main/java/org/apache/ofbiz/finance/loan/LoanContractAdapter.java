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

package org.apache.ofbiz.finance.loan;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.ofbiz.accounting.invoice.InvoiceWorker;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.finance.common.DelinquencyComputation;
import org.apache.ofbiz.finance.common.FinanceCashFlow;
import org.apache.ofbiz.finance.common.FinanceContractAdapter;
import org.apache.ofbiz.finance.common.FinanceContractHelper;

/**
 * Loan-layer implementation of {@link FinanceContractAdapter} (STEP L0).
 * Delinquency of a loan is derived from the current revision of the confirmed
 * repayment schedule and the open amount of its installment invoices.
 */
public final class LoanContractAdapter implements FinanceContractAdapter {

    private static final int SCALE = 2;
    private static final RoundingMode ROUNDING = RoundingMode.HALF_UP;

    @Override
    public String getContractTypeId() {
        return FinanceContractHelper.TYPE_LOAN;
    }

    @Override
    public String getAgreementIdField() {
        return "loanAgreementId";
    }

    @Override
    public String getAgreementEntityName() {
        return "LoanAgreement";
    }

    @Override
    public String getDescriptionPrefix() {
        return "Loan";
    }

    @Override
    public String findContractIdByAgreementId(Delegator delegator, String agreementId)
            throws GenericEntityException {
        GenericValue agreement = EntityQuery.use(delegator).from("LoanAgreement")
                .where("loanAgreementId", agreementId).queryOne();
        return agreement == null ? null : agreement.getString("financeContractId");
    }

    @Override
    public GenericValue findAgreement(Delegator delegator, String financeContractId)
            throws GenericEntityException {
        return EntityQuery.use(delegator).from("LoanAgreement")
                .where("financeContractId", financeContractId).cache(false).queryFirst();
    }

    @Override
    public boolean isActive(GenericValue agreement) {
        return "LOANAGR_ACTIVE".equals(agreement.getString("statusId"));
    }

    @Override
    public String getOrganizationPartyId(Delegator delegator, GenericValue agreement)
            throws GenericEntityException {
        GenericValue finAccount = agreement.getRelatedOne("FinAccount", false);
        return finAccount == null ? null : finAccount.getString("organizationPartyId");
    }

    @Override
    public DelinquencyComputation computeDelinquency(Delegator delegator, GenericValue agreement,
            Timestamp asOfDate) throws GenericEntityException {
        String loanAgreementId = agreement.getString("loanAgreementId");
        BigDecimal overduePrincipal = BigDecimal.ZERO;
        BigDecimal overdueInterest = BigDecimal.ZERO;
        Timestamp oldestDueDate = null;

        List<GenericValue> schedule = EntityQuery.use(delegator)
                .from("LoanAgreementRepaymentSchedule")
                .where("loanAgreementId", loanAgreementId,
                        "scheduleRevisionNumber",
                        FinanceAccountingServices.currentScheduleRevision(delegator, loanAgreementId))
                .orderBy("dueDate", "installmentNumber").queryList();
        for (GenericValue installment : schedule) {
            Timestamp dueDate = installment.getTimestamp("dueDate");
            if (dueDate == null || dueDate.after(asOfDate)) {
                continue;
            }
            BigDecimal scheduledPrincipal = defaultZero(installment.getBigDecimal("principalAmount"));
            BigDecimal scheduledInterest = defaultZero(installment.getBigDecimal("interestAmount"));
            BigDecimal overdueForInstallment = scheduledPrincipal.add(scheduledInterest);

            GenericValue link = EntityQuery.use(delegator).from("LoanInstallmentInvoice")
                    .where("loanAgreementId", loanAgreementId,
                            "installmentNumber", installment.getLong("installmentNumber")).queryOne();
            if (link != null && link.getString("invoiceId") != null) {
                GenericValue invoice = EntityQuery.use(delegator).from("Invoice")
                        .where("invoiceId", link.getString("invoiceId")).queryOne();
                if (invoice != null && ("INVOICE_PAID".equals(invoice.getString("statusId"))
                        || "INVOICE_WRITEOFF".equals(invoice.getString("statusId"))
                        || "INVOICE_CANCELLED".equals(invoice.getString("statusId")))) {
                    continue;
                }
                overdueForInstallment = defaultZero(InvoiceWorker.getInvoiceNotApplied(invoice));
            }
            BigDecimal unappliedInterest = overdueForInstallment.min(scheduledInterest);
            BigDecimal unappliedPrincipal = overdueForInstallment.subtract(unappliedInterest)
                    .min(scheduledPrincipal).max(BigDecimal.ZERO);
            overdueInterest = overdueInterest.add(unappliedInterest);
            overduePrincipal = overduePrincipal.add(unappliedPrincipal);
            if (oldestDueDate == null) {
                oldestDueDate = dueDate;
            }
        }

        long daysPastDue = 0;
        if (oldestDueDate != null) {
            LocalDate dueDay = oldestDueDate.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
            LocalDate asOfDay = asOfDate.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
            daysPastDue = Math.max(ChronoUnit.DAYS.between(dueDay, asOfDay), 0L);
        }
        return new DelinquencyComputation(daysPastDue,
                overduePrincipal.setScale(SCALE, ROUNDING),
                overdueInterest.setScale(SCALE, ROUNDING));
    }

    @Override
    public List<String> findOpenInvoiceIds(Delegator delegator, GenericValue agreement)
            throws GenericEntityException {
        List<String> invoiceIds = new ArrayList<>();
        for (GenericValue link : EntityQuery.use(delegator).from("LoanInstallmentInvoice")
                .where("loanAgreementId", agreement.getString("loanAgreementId")).queryList()) {
            String invoiceId = link.getString("invoiceId");
            if (invoiceId == null) {
                continue;
            }
            GenericValue invoice = EntityQuery.use(delegator).from("Invoice")
                    .where("invoiceId", invoiceId).queryOne();
            if (invoice == null || "INVOICE_PAID".equals(invoice.getString("statusId"))
                    || "INVOICE_WRITEOFF".equals(invoice.getString("statusId"))) {
                continue;
            }
            invoiceIds.add(invoiceId);
        }
        return invoiceIds;
    }

    @Override
    public Map<String, Object> getAgreementKeyFields(GenericValue agreement) {
        return UtilMisc.toMap("loanAgreementId", agreement.getString("loanAgreementId"));
    }

    /**
     * STEP L23: billed unpaid installments and the confirmed schedule not billed
     * yet, as of the date. The billed amount is split interest first, then
     * principal (the inverse allocation of a receipt, same as the delinquency
     * computation). Unbilled rows use the current schedule revision.
     */
    @Override
    public List<FinanceCashFlow> projectCashFlows(Delegator delegator, GenericValue agreement, Timestamp asOfDate)
            throws GenericEntityException {
        String loanAgreementId = agreement.getString("loanAgreementId");
        String financeContractId = agreement.getString("financeContractId");
        String currencyUomId = agreement.getString("currencyUomId");
        List<FinanceCashFlow> flows = new ArrayList<>();
        Set<Long> billedInstallments = new HashSet<>();

        for (GenericValue link : EntityQuery.use(delegator).from("LoanInstallmentInvoice")
                .where("loanAgreementId", loanAgreementId).orderBy("dueDate", "installmentNumber").queryList()) {
            Long installmentNumber = link.getLong("installmentNumber");
            if (installmentNumber != null) {
                billedInstallments.add(installmentNumber);
            }
            String invoiceId = link.getString("invoiceId");
            GenericValue invoice = EntityQuery.use(delegator).from("Invoice").where("invoiceId", invoiceId)
                    .cache(false).queryOne();
            if (invoice == null || isSettled(invoice)) {
                continue;
            }
            BigDecimal unpaid = defaultZero(InvoiceWorker.getInvoiceNotApplied(invoice));
            if (unpaid.signum() <= 0) {
                continue;
            }
            BigDecimal interest = defaultZero(link.getBigDecimal("interestAmount"));
            BigDecimal principal = defaultZero(link.getBigDecimal("principalAmount"));
            BigDecimal unpaidInterest = unpaid.min(interest).max(BigDecimal.ZERO);
            BigDecimal unpaidPrincipal = unpaid.subtract(unpaidInterest).min(principal).max(BigDecimal.ZERO);
            Timestamp dueDate = link.getTimestamp("dueDate");
            addFlow(flows, financeContractId, FinanceContractHelper.TYPE_LOAN, dueDate,
                    FinanceCashFlow.FLOW_INTEREST, unpaidInterest, currencyUomId,
                    FinanceCashFlow.CERTAINTY_BILLED, invoiceId);
            addFlow(flows, financeContractId, FinanceContractHelper.TYPE_LOAN, dueDate,
                    FinanceCashFlow.FLOW_PRINCIPAL, unpaidPrincipal, currencyUomId,
                    FinanceCashFlow.CERTAINTY_BILLED, invoiceId);
        }

        long revision = FinanceAccountingServices.currentScheduleRevision(delegator, loanAgreementId);
        for (GenericValue row : EntityQuery.use(delegator).from("LoanAgreementRepaymentSchedule")
                .where("loanAgreementId", loanAgreementId, "scheduleRevisionNumber", revision)
                .orderBy("dueDate", "installmentNumber").queryList()) {
            Timestamp dueDate = row.getTimestamp("dueDate");
            if (dueDate == null || dueDate.before(asOfDate)) {
                continue;
            }
            Long installmentNumber = row.getLong("installmentNumber");
            if (installmentNumber != null && billedInstallments.contains(installmentNumber)) {
                continue;
            }
            BigDecimal principal = defaultZero(row.getBigDecimal("principalAmount"));
            BigDecimal outstandingBefore = defaultZero(row.getBigDecimal("remainingBalance")).add(principal);
            FinanceCashFlow interestFlow = flow(financeContractId, FinanceContractHelper.TYPE_LOAN, dueDate,
                    FinanceCashFlow.FLOW_INTEREST, defaultZero(row.getBigDecimal("interestAmount")), currencyUomId,
                    FinanceCashFlow.CERTAINTY_SCHEDULED, String.valueOf(installmentNumber));
            interestFlow.setPeriodFromDate(row.getTimestamp("interestFromDate"));
            interestFlow.setPeriodThruDate(row.getTimestamp("interestThruDate"));
            interestFlow.setOutstandingPrincipalBefore(outstandingBefore);
            addFlow(flows, interestFlow);
            FinanceCashFlow principalFlow = flow(financeContractId, FinanceContractHelper.TYPE_LOAN, dueDate,
                    FinanceCashFlow.FLOW_PRINCIPAL, principal, currencyUomId,
                    FinanceCashFlow.CERTAINTY_SCHEDULED, String.valueOf(installmentNumber));
            principalFlow.setPeriodFromDate(row.getTimestamp("interestFromDate"));
            principalFlow.setPeriodThruDate(row.getTimestamp("interestThruDate"));
            principalFlow.setOutstandingPrincipalBefore(outstandingBefore);
            addFlow(flows, principalFlow);
        }
        return flows;
    }

    private static boolean isSettled(GenericValue invoice) {
        String status = invoice.getString("statusId");
        return "INVOICE_PAID".equals(status) || "INVOICE_WRITEOFF".equals(status)
                || "INVOICE_CANCELLED".equals(status);
    }

    private static FinanceCashFlow flow(String financeContractId, String contractTypeId, Timestamp flowDate,
            String flowType, BigDecimal amount, String currencyUomId, String certainty, String sourceRef) {
        FinanceCashFlow flow = new FinanceCashFlow(financeContractId, contractTypeId, flowDate, flowType, amount,
                currencyUomId, certainty);
        flow.setSourceRef(sourceRef);
        return flow;
    }

    private static void addFlow(List<FinanceCashFlow> flows, String financeContractId, String contractTypeId,
            Timestamp flowDate, String flowType, BigDecimal amount, String currencyUomId, String certainty,
            String sourceRef) {
        if (amount != null && amount.signum() != 0) {
            flows.add(flow(financeContractId, contractTypeId, flowDate, flowType, amount, currencyUomId, certainty,
                    sourceRef));
        }
    }

    private static void addFlow(List<FinanceCashFlow> flows, FinanceCashFlow flow) {
        if (flow.getAmount() != null && flow.getAmount().signum() != 0) {
            flows.add(flow);
        }
    }

    private static BigDecimal defaultZero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
