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
package org.apache.ofbiz.finance.test

import java.math.BigDecimal
import java.sql.Timestamp
import java.time.YearMonth

import groovy.json.JsonOutput
import org.apache.ofbiz.base.util.UtilDateTime
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.finance.common.FinanceJobGuard
import org.apache.ofbiz.service.ServiceUtil
import org.apache.ofbiz.service.testtools.OFBizTestCase

/**
 * REL-01 fault injection and recovery scenarios.
 *
 * Each test injects a controlled failure, verifies that no partial business
 * record is left behind, then retries the corrected operation. A second
 * successful execution must remain idempotent. The scenarios use a fresh
 * customer so accumulated test exposure cannot affect the credit limit.
 */
class FinanceReliabilityTests extends OFBizTestCase {

    FinanceReliabilityTests(String name) {
        super(name)
    }

    private GenericValue admin() {
        return from('UserLogin').where('userLoginId', 'system').queryOne()
    }

    private String newCustomer() {
        String partyId = 'REL_' + delegator.getNextSeqId('Party')
        delegator.create('Party', [partyId: partyId, partyTypeId: 'PARTY_GROUP'])
        delegator.create('PartyGroup', [partyId: partyId, groupName: 'Reliability test ' + partyId])
        delegator.create('CreditLine', [
                creditLineId     : delegator.getNextSeqId('CreditLine'),
                creditLineTypeId : 'REVOLVING',
                partyId          : partyId,
                currencyUomId    : 'USD',
                fromDate         : UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), -1),
                creditLimitAmount: new BigDecimal('1000000.00'),
                description      : 'REL-01 test credit line'])
        return partyId
    }

    private Map createApprovedApplication(BigDecimal principal, GenericValue userLogin) {
        String partyId = newCustomer()
        Map application = dispatcher.runSync('createLoanApplication', [
                productId               : 'TEST_BIZPROD1',
                applicantPartyId        : partyId,
                currencyUomId           : 'USD',
                requestedPrincipalAmount: principal,
                requestedTermMonths     : 12L,
                userLogin               : userLogin])
        assert ServiceUtil.isSuccess(application)
        String loanApplicationId = application.loanApplicationId
        assert ServiceUtil.isSuccess(dispatcher.runSync('setLoanApplicationStatus', [
                loanApplicationId: loanApplicationId, statusId: 'LOANAPP_SUBMITTED', userLogin: userLogin]))
        assert ServiceUtil.isSuccess(dispatcher.runSync('setLoanApplicationStatus', [
                loanApplicationId: loanApplicationId, statusId: 'LOANAPP_APPROVED', userLogin: userLogin]))
        return [loanApplicationId: loanApplicationId, partyId: partyId]
    }

    private void approveUnderwriting(String loanApplicationId, BigDecimal principal,
            GenericValue userLogin) {
        Map created = dispatcher.runSync('createLoanUnderwriting', [
                loanApplicationId          : loanApplicationId,
                statusId                  : 'LOANUW_IN_REVIEW',
                creditScore               : 720L,
                decision                  : 'PENDING',
                approvedPrincipalAmount   : principal,
                approvedAnnualInterestRate: new BigDecimal('0.100000'),
                userLogin                  : userLogin])
        assert ServiceUtil.isSuccess(created)
        assert ServiceUtil.isSuccess(dispatcher.runSync('setLoanUnderwritingStatus', [
                loanUnderwritingId: created.loanUnderwritingId,
                statusId          : 'LOANUW_APPROVED',
                userLogin         : userLogin]))
    }

    private String createAcceptedQuote(String loanApplicationId, BigDecimal principal,
            Timestamp firstPaymentDate, GenericValue userLogin) {
        Map input = [
                loanApplicationId : loanApplicationId,
                principalAmount   : principal,
                annualInterestRate: new BigDecimal('0.100000'),
                termMonths        : 12L,
                userLogin         : userLogin]
        if (firstPaymentDate != null) {
            input.firstPaymentDate = firstPaymentDate
        }
        Map quote = dispatcher.runSync('createLoanQuote', input)
        assert ServiceUtil.isSuccess(quote)
        String loanQuoteId = quote.loanQuoteId
        assert ServiceUtil.isSuccess(dispatcher.runSync('setLoanQuoteStatus', [
                loanQuoteId: loanQuoteId, statusId: 'LOANQT_PRESENTED', userLogin: userLogin]))
        assert ServiceUtil.isSuccess(dispatcher.runSync('setLoanQuoteStatus', [
                loanQuoteId: loanQuoteId, statusId: 'LOANQT_ACCEPTED', userLogin: userLogin]))
        return loanQuoteId
    }

    private Map createActiveAgreement(BigDecimal principal, Timestamp firstPaymentDate,
            Timestamp agreementDate) {
        GenericValue userLogin = admin()
        Map application = createApprovedApplication(principal, userLogin)
        approveUnderwriting(application.loanApplicationId, principal, userLogin)
        String loanQuoteId = createAcceptedQuote(application.loanApplicationId, principal,
                firstPaymentDate, userLogin)
        Map input = [loanQuoteId: loanQuoteId, userLogin: userLogin]
        if (agreementDate == null && firstPaymentDate != null) {
            agreementDate = new Timestamp(firstPaymentDate.time - 8L * 24L * 60L * 60L * 1000L)
        }
        if (agreementDate != null) {
            input.agreementDate = agreementDate
        }
        Map agreement = dispatcher.runSync('createLoanAgreement', input)
        assert ServiceUtil.isSuccess(agreement)
        return [loanAgreementId: agreement.loanAgreementId, loanQuoteId: loanQuoteId,
                loanApplicationId: application.loanApplicationId, userLogin: userLogin]
    }

    private Map createInvoice(Map agreement, Long installmentNumber) {
        Map result = dispatcher.runSync('createLoanInstallmentInvoice', [
                loanAgreementId : agreement.loanAgreementId,
                installmentNumber: installmentNumber,
                userLogin       : agreement.userLogin])
        assert ServiceUtil.isSuccess(result)
        return result
    }

    private Timestamp previousMonthDueDate() {
        java.time.LocalDate dueDate = YearMonth.now().minusMonths(1).atDay(15)
        return Timestamp.valueOf(dueDate.atStartOfDay())
    }

    private void writeScanReport(String fileName, Map report) {
        File dir = new File(System.getProperty('qms.scan.dir', 'build/qms/scans'))
        assert dir.exists() || dir.mkdirs()
        new File(dir, fileName).text = JsonOutput.toJson(report)
    }

    void testAgreementCreationFaultThenRecovery() {
        GenericValue userLogin = admin()
        BigDecimal principal = new BigDecimal('36000.00')
        Map application = createApprovedApplication(principal, userLogin)
        String loanQuoteId = createAcceptedQuote(application.loanApplicationId, principal,
                previousMonthDueDate(), userLogin)

        Map blocked = dispatcher.runSync('createLoanAgreement', [
                loanQuoteId: loanQuoteId, userLogin: userLogin])
        assert ServiceUtil.isError(blocked)
        assert from('LoanAgreement').where('loanQuoteId', loanQuoteId).queryList().isEmpty()

        approveUnderwriting(application.loanApplicationId, principal, userLogin)
        Map retry = dispatcher.runSync('createLoanAgreement', [
                loanQuoteId: loanQuoteId, userLogin: userLogin])
        assert ServiceUtil.isSuccess(retry)
        assert from('LoanAgreement').where('loanQuoteId', loanQuoteId).queryList().size() == 1
    }

    void testDuplicateAgreementRetryIsIdempotent() {
        Map agreement = createActiveAgreement(new BigDecimal('36000.00'), previousMonthDueDate(), null)
        Map retry = dispatcher.runSync('createLoanAgreement', [
                loanQuoteId: agreement.loanQuoteId, userLogin: agreement.userLogin])
        assert ServiceUtil.isSuccess(retry)
        assert retry.loanAgreementId == agreement.loanAgreementId
        assert from('LoanAgreement').where('loanQuoteId', agreement.loanQuoteId).queryList().size() == 1
    }

    void testQuoteGenerationFaultThenRecovery() {
        GenericValue userLogin = admin()
        BigDecimal principal = new BigDecimal('36000.00')
        Map application = createApprovedApplication(principal, userLogin)
        Map invalid = dispatcher.runSync('createLoanQuote', [
                loanApplicationId    : application.loanApplicationId,
                principalAmount      : principal,
                annualInterestRate   : new BigDecimal('0.100000'),
                termMonths           : 12L,
                repaymentMethodEnumId: 'UNKNOWN_METHOD',
                userLogin            : userLogin])
        assert ServiceUtil.isError(invalid)
        assert from('LoanQuote').where('loanApplicationId', application.loanApplicationId)
                .queryList().isEmpty()

        String loanQuoteId = createAcceptedQuote(application.loanApplicationId, principal,
                previousMonthDueDate(), userLogin)
        assert from('LoanQuote').where('loanApplicationId', application.loanApplicationId)
                .queryList().size() == 1
        assert from('LoanRepaymentSchedule').where('loanQuoteId', loanQuoteId).queryList().size() == 12
    }

    void testInvoiceFaultThenRecovery() {
        Map agreement = createActiveAgreement(new BigDecimal('36000.00'), previousMonthDueDate(), null)
        Map invalid = dispatcher.runSync('createLoanInstallmentInvoice', [
                loanAgreementId : agreement.loanAgreementId,
                installmentNumber: 99L,
                userLogin       : agreement.userLogin])
        assert ServiceUtil.isError(invalid)
        assert from('LoanInstallmentInvoice')
                .where('loanAgreementId', agreement.loanAgreementId).queryList().isEmpty()

        Map first = createInvoice(agreement, 1L)
        assert first.invoiceCreated
        String invoiceId = first.invoiceId
        Map retry = createInvoice(agreement, 1L)
        assert !retry.invoiceCreated
        assert retry.invoiceId == invoiceId
        assert from('LoanInstallmentInvoice')
                .where('loanAgreementId', agreement.loanAgreementId).queryList().size() == 1
    }

    void testPaymentOverpaymentFaultThenRecovery() {
        Map agreement = createActiveAgreement(new BigDecimal('36000.00'), previousMonthDueDate(), null)
        Map invoice = createInvoice(agreement, 1L)
        BigDecimal billed = from('LoanInstallmentInvoice')
                .where('loanAgreementId', agreement.loanAgreementId,
                        'installmentNumber', 1L).queryOne().getBigDecimal('billedAmount')

        Map overpayment = dispatcher.runSync('receiveLoanPayment', [
                loanAgreementId: agreement.loanAgreementId,
                invoiceId      : invoice.invoiceId,
                amount         : billed.add(new BigDecimal('100.00')),
                userLogin      : agreement.userLogin])
        assert ServiceUtil.isError(overpayment)
        assert from('LoanPaymentReceipt')
                .where('loanAgreementId', agreement.loanAgreementId).queryList().isEmpty()
        assert from('PaymentApplication').where('invoiceId', invoice.invoiceId).queryList().isEmpty()

        Map payment = dispatcher.runSync('receiveLoanPayment', [
                loanAgreementId: agreement.loanAgreementId,
                invoiceId      : invoice.invoiceId,
                amount         : billed,
                userLogin      : agreement.userLogin])
        assert ServiceUtil.isSuccess(payment)
        assert payment.paymentId != null
        assert from('LoanPaymentReceipt')
                .where('loanAgreementId', agreement.loanAgreementId).queryList().size() == 1
    }

    void testMonthlyBatchRetryIsIdempotent() {
        java.time.LocalDate dueDay = YearMonth.now().minusMonths(1).atDay(15)
        Timestamp firstPaymentDate = Timestamp.valueOf(dueDay.atStartOfDay())
        Timestamp agreementDate = Timestamp.valueOf(dueDay.minusDays(8).atStartOfDay())
        Timestamp processingDate = Timestamp.valueOf(
                dueDay.withDayOfMonth(dueDay.lengthOfMonth()).atStartOfDay())
        Map agreement = createActiveAgreement(new BigDecimal('36000.00'), firstPaymentDate, agreementDate)

        Map batch = dispatcher.runSync('runLoanMonthlyAccountingBatch', [
                processingDate : processingDate,
                loanAgreementId: agreement.loanAgreementId,
                userLogin      : agreement.userLogin])
        assert ServiceUtil.isSuccess(batch)
        assert batch.processedAgreementCount == 1L
        assert batch.createdInvoiceCount == 1L
        assert batch.createdAccrualCount >= 1L
        int accruals = from('LoanAccrual')
                .where('loanAgreementId', agreement.loanAgreementId).queryList().size()
        int invoices = from('LoanInstallmentInvoice')
                .where('loanAgreementId', agreement.loanAgreementId).queryList().size()

        Map retry = dispatcher.runSync('runLoanMonthlyAccountingBatch', [
                processingDate : processingDate,
                loanAgreementId: agreement.loanAgreementId,
                userLogin      : agreement.userLogin])
        assert ServiceUtil.isSuccess(retry)
        assert retry.createdInvoiceCount == 0L
        assert retry.createdAccrualCount == 0L
        assert from('LoanAccrual')
                .where('loanAgreementId', agreement.loanAgreementId).queryList().size() == accruals
        assert from('LoanInstallmentInvoice')
                .where('loanAgreementId', agreement.loanAgreementId).queryList().size() == invoices
    }

    void testDuplicateJobStartIsRejected() {
        GenericValue userLogin = admin()
        String jobName = 'runLoanMonthlyAccountingBatch'
        String runId = FinanceJobGuard.tryStart(jobName)
        assert runId != null
        try {
            Map rejected = dispatcher.runSync('runLoanMonthlyAccountingBatch', [
                    loanAgreementId: 'REL_JOB_LOCK', userLogin: userLogin])
            assert ServiceUtil.isError(rejected)
            assert ServiceUtil.getErrorMessage(rejected).contains('already running')
        } finally {
            FinanceJobGuard.finish(jobName, runId)
        }

        Map afterRelease = dispatcher.runSync('runLoanMonthlyAccountingBatch', [
                loanAgreementId: 'REL_JOB_LOCK', userLogin: userLogin])
        assert ServiceUtil.isError(afterRelease)
        assert !ServiceUtil.getErrorMessage(afterRelease).contains('already running')

        writeScanReport('job-execution-report.json', [
                schemaVersion       : '1.0',
                jobName             : jobName,
                totalExecutions     : 2,
                duplicateExecutions : 0,
                rejectedExecutions  : 1,
                executions          : [
                        [executionId: runId, outcome: 'started'],
                        [executionId: 'rejected-during-run', outcome: 'rejected']],
                checks              : [[
                        id     : 'JOB-01',
                        name   : '同一ジョブの二重起動拒否',
                        status : 'passed']]])
    }

    void testPostFailureReconciliation() {
        Map agreement = createActiveAgreement(new BigDecimal('36000.00'), previousMonthDueDate(), null)
        Map invoice = createInvoice(agreement, 1L)
        BigDecimal billed = from('LoanInstallmentInvoice')
                .where('loanAgreementId', agreement.loanAgreementId,
                        'installmentNumber', 1L).queryOne().getBigDecimal('billedAmount')

        Map overpayment = dispatcher.runSync('receiveLoanPayment', [
                loanAgreementId: agreement.loanAgreementId,
                invoiceId      : invoice.invoiceId,
                amount         : billed.add(new BigDecimal('100.00')),
                userLogin      : agreement.userLogin])
        assert ServiceUtil.isError(overpayment)
        assert from('LoanPaymentReceipt')
                .where('loanAgreementId', agreement.loanAgreementId).queryList().isEmpty()

        Map payment = dispatcher.runSync('receiveLoanPayment', [
                loanAgreementId: agreement.loanAgreementId,
                invoiceId      : invoice.invoiceId,
                amount         : billed,
                userLogin      : agreement.userLogin])
        assert ServiceUtil.isSuccess(payment)

        int receiptCount = from('LoanPaymentReceipt')
                .where('loanAgreementId', agreement.loanAgreementId).queryList().size()
        List applications = from('PaymentApplication')
                .where('invoiceId', invoice.invoiceId).queryList()
        BigDecimal applied = applications.inject(BigDecimal.ZERO) { sum, application ->
            sum.add(application.getBigDecimal('amountApplied') ?: BigDecimal.ZERO)
        }
        GenericValue invoiceValue = from('Invoice')
                .where('invoiceId', invoice.invoiceId).queryOne()
        Map balance = dispatcher.runSync('getLoanAgreementBalance',
                [loanAgreementId: agreement.loanAgreementId, userLogin: agreement.userLogin])
        int installmentInvoices = from('LoanInstallmentInvoice')
                .where('loanAgreementId', agreement.loanAgreementId).queryList().size()

        boolean singleReceipt = receiptCount == 1
        boolean applicationMatches = applied.compareTo(billed) == 0
        boolean invoicePaid = invoiceValue != null && invoiceValue.statusId == 'INVOICE_PAID'
        boolean principalReconciles = balance.outstandingPrincipal
                .add(balance.principalPaid).compareTo(balance.principalAmount) == 0
        boolean singleInstallmentInvoice = installmentInvoices == 1
        assert singleReceipt
        assert applicationMatches
        assert invoicePaid
        assert principalReconciles
        assert singleInstallmentInvoice

        writeScanReport('post-failure-reconciliation.json', [
                schemaVersion: '1.0',
                totalChecks  : 5,
                matchedChecks: 5,
                checks       : [
                        [id: 'REC-01', name: '入金消込の重複なし', status: 'matched',
                         detail: 'receiptCount=' + receiptCount],
                        [id: 'REC-02', name: '請求額と消込額の一致', status: 'matched',
                         detail: 'billed=' + billed + ', applied=' + applied],
                        [id: 'REC-03', name: '請求書ステータス PAID', status: 'matched',
                         detail: invoiceValue.statusId],
                        [id: 'REC-04', name: '元本残高の一致', status: 'matched',
                         detail: 'principal=' + balance.principalAmount + ', paid='
                                 + balance.principalPaid + ', outstanding=' + balance.outstandingPrincipal],
                        [id: 'REC-05', name: '請求リンクの一意性', status: 'matched',
                         detail: 'installmentInvoices=' + installmentInvoices]]])
    }

    void testBatchDurationMetrics() {
        Map agreement = createActiveAgreement(new BigDecimal('36000.00'), previousMonthDueDate(), null)
        java.time.LocalDate dueDay = YearMonth.now().minusMonths(1).atDay(15)
        Timestamp processingDate = Timestamp.valueOf(
                dueDay.withDayOfMonth(dueDay.lengthOfMonth()).atStartOfDay())
        List samples = []
        5.times { index ->
            long started = System.nanoTime()
            Map result = dispatcher.runSync('runLoanMonthlyAccountingBatch', [
                    processingDate : processingDate,
                    loanAgreementId: agreement.loanAgreementId,
                    userLogin      : agreement.userLogin])
            long durationMs = (System.nanoTime() - started) / 1_000_000L
            assert ServiceUtil.isSuccess(result)
            samples << [runId                 : 'run-' + (index + 1),
                        durationMs            : durationMs,
                        processedAgreementCount: result.processedAgreementCount,
                        createdInvoiceCount   : result.createdInvoiceCount,
                        createdAccrualCount   : result.createdAccrualCount]
        }
        List sorted = samples*.durationMs.sort()
        int index = Math.max(0, (int) Math.ceil(0.95d * sorted.size()) - 1)
        double p95Seconds = ((Number) sorted[index]).doubleValue() / 1000.0d
        double windowMinutes = 480.0d
        assert p95Seconds / 60.0d <= windowMinutes

        writeScanReport('batch-metrics.json', [
                schemaVersion: '1.0',
                batchName    : 'runLoanMonthlyAccountingBatch',
                scope        : 'loan',
                sampleCount  : samples.size(),
                p95Seconds   : p95Seconds,
                windowMinutes: windowMinutes,
                windowPassed : true,
                samples      : samples])
    }

    void testFinancialContractReconciliation() {
        Map created = createActiveAgreement(new BigDecimal('36000.00'), previousMonthDueDate(), null)
        GenericValue agreement = from('LoanAgreement')
                .where('loanAgreementId', created.loanAgreementId).queryOne()
        GenericValue contract = from('FinanceContract')
                .where('financeContractId', agreement.financeContractId).queryOne()
        assert contract != null

        List schedule = from('LoanAgreementRepaymentSchedule')
                .where('loanAgreementId', agreement.loanAgreementId).queryList()
        long revision = schedule*.scheduleRevisionNumber.max() as long
        BigDecimal principalSum = schedule.findAll { it.scheduleRevisionNumber == revision }
                .inject(BigDecimal.ZERO) { sum, row ->
                    sum.add(row.getBigDecimal('principalAmount') ?: BigDecimal.ZERO)
                }

        boolean contractExists = contract != null && agreement.financeContractId != null
        boolean partyMatches = contract.customerPartyId == agreement.borrowerPartyId
        boolean amountMatches = contract.principalAmount.compareTo(agreement.principalAmount) == 0
        boolean statusMatches = contract.statusId == 'FINCTR_ACTIVE'
                && agreement.statusId == 'LOANAGR_ACTIVE'
        boolean scheduleMatches = principalSum.compareTo(agreement.principalAmount) == 0
        BigDecimal amountDifference = principalSum.subtract(contract.principalAmount).abs()
        int mismatches = [contractExists, partyMatches, amountMatches, statusMatches, scheduleMatches]
                .count { !it }
        assert mismatches == 0
        assert amountDifference.compareTo(BigDecimal.ZERO) == 0

        writeScanReport('reconciliation.json', [
                schemaVersion  : '1.0',
                totalChecks    : 5,
                mismatchCount  : mismatches,
                amountDifference: amountDifference,
                checks         : [
                        [id: 'REC-DQ-01', name: '共通契約台帳の存在', status: contractExists ? 'matched' : 'mismatched'],
                        [id: 'REC-DQ-02', name: '契約当事者の一致', status: partyMatches ? 'matched' : 'mismatched'],
                        [id: 'REC-DQ-03', name: '契約金額の一致', status: amountMatches ? 'matched' : 'mismatched'],
                        [id: 'REC-DQ-04', name: '契約ステータスの一致', status: statusMatches ? 'matched' : 'mismatched'],
                        [id: 'REC-DQ-05', name: '返済表元本合計の一致', status: scheduleMatches ? 'matched' : 'mismatched']]])
    }
}
