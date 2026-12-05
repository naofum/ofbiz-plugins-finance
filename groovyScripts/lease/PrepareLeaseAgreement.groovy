/*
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
 */

// Screen data for ManageLeaseAgreement (STEP L2): agreement header, asset lines
// and the current revision of the confirmed lease payment schedule.

import org.apache.ofbiz.accounting.invoice.InvoiceWorker
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.finance.common.FinanceWorkEffortHelper
import org.apache.ofbiz.finance.lease.LeaseAccountingServices
import org.apache.ofbiz.finance.lease.LeaseMaintenanceServices

GenericValue leaseAgreement = from('LeaseAgreement').where('leaseAgreementId', parameters.leaseAgreementId).queryOne()
context.leaseAgreement = leaseAgreement
if (leaseAgreement == null) {
    return
}
context.leaseAgreementId = leaseAgreement.leaseAgreementId
context.currencyUomId = leaseAgreement.currencyUomId
context.showFixedAsset = true
// Asset lines with their purchase (STEP L3).
context.assetLines = from('LeaseAgreementAsset').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('assetSeqId').queryList().collect { GenericValue a ->
    GenericValue purchase = from('LeaseAssetPurchase').where('leaseAgreementId', a.leaseAgreementId, 'assetSeqId', a.assetSeqId).queryOne()
    Map row = new LinkedHashMap(a.getAllFields())
    row.invoiceId = purchase?.invoiceId
    row.paymentId = purchase?.paymentId
    row.purchaseDate = purchase?.purchaseDate
    row.canPurchase = leaseAgreement.statusId == 'LEASEAGR_CONTRACTED' && purchase == null
    row.canPay = purchase != null && !purchase.paymentId
    return row
}
context.allPurchased = context.assetLines.every { it.invoiceId }
context.leaseAcceptance = from('LeaseAcceptance').where('leaseAgreementId', leaseAgreement.leaseAgreementId).queryOne()
context.canAccept = leaseAgreement.statusId == 'LEASEAGR_CONTRACTED' && context.allPurchased
GenericValue latest = from('LeaseAgreementPaymentSchedule').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('-scheduleRevisionNumber').queryFirst()
context.scheduleRevisionNumber = latest?.scheduleRevisionNumber
context.scheduleRows = latest == null ? [] : from('LeaseAgreementPaymentSchedule')
        .where('leaseAgreementId', leaseAgreement.leaseAgreementId, 'scheduleRevisionNumber', latest.scheduleRevisionNumber)
        .orderBy('installmentNumber').queryList()
// STEP L9: lease payment components (definition list)
context.componentLines = from('LeaseAgreementComponent').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('componentSeqId').queryList()
context.canCancel = leaseAgreement.statusId == 'LEASEAGR_CONTRACTED' && !context.assetLines.any { it.invoiceId }

// STEP L4: billing, deferred profit release, payments and the collection status.
context.isActive = leaseAgreement.statusId == 'LEASEAGR_ACTIVE'
context.leaseInvoices = from('LeaseInstallmentInvoice').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('installmentNumber').queryList().collect { GenericValue link ->
    Map row = new LinkedHashMap(link.getAllFields())
    GenericValue invoice = from('Invoice').where('invoiceId', link.invoiceId).queryOne()
    row.invoiceStatusId = invoice?.statusId
    row.notApplied = invoice == null ? null : InvoiceWorker.getInvoiceNotApplied(invoice)
    return row
}
context.profitRecognitions = from('LeaseProfitRecognition').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('fromDate').queryList()
context.paymentReceipts = from('LeasePaymentReceipt').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('receiptDate').queryList()
context.leaseBalance = LeaseAccountingServices.computeBalance(delegator, leaseAgreement)
// STEP L12: operating lease depreciation.
context.isOperating = leaseAgreement.leaseClassEnumId == 'LEASE_CLS_OPERATING'
context.depreciations = context.isOperating ? from('LeaseAssetDepreciation').where('leaseAgreementId', leaseAgreement.leaseAgreementId).orderBy('periodNumber', 'assetSeqId').queryList() : []

// STEP L6: delinquency records of the common layer (keyed by financeContractId).
String financeContractId = leaseAgreement.financeContractId
context.leaseDelinquencies = from('LoanDelinquency').where('financeContractId', financeContractId)
        .orderBy('-asOfDate').queryList()
context.leaseLateFeeAccruals = from('LoanLateFeeAccrual').where('financeContractId', financeContractId)
        .orderBy('fromDate').queryList()
context.leaseDunningNotices = from('LoanDunningNotice').where('financeContractId', financeContractId)
        .orderBy('noticeDate').queryList()
context.leaseDelinquencyActions = from('LoanDelinquencyAction').where('financeContractId', financeContractId)
        .orderBy('actionDate').queryList()

// STEP L7: expiry (notice, settlements per asset) and the contract tasks (core WorkEffort).
context.isTransferLease = leaseAgreement.leaseClassEnumId == 'LEASE_CLS_FIN_TRANS'
context.expiryNotice = from('LeaseExpiryNotice').where('leaseAgreementId', leaseAgreement.leaseAgreementId).queryOne()
context.settlements = from('LeaseAssetSettlement').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('assetSeqId').queryList()
context.assetLines.each { Map row ->
    row.canReturn = context.isActive && !context.isTransferLease && row.assetStatusId == 'LSAST_LEASED'
    row.canDispose = row.assetStatusId == 'LSAST_RETURNED'
}
context.returnedAssets = context.assetLines.findAll { it.canDispose }
context.canTransfer = context.isActive && context.isTransferLease
context.canIssueNotice = context.isActive && context.expiryNotice == null
context.contractTasks = FinanceWorkEffortHelper.listTasks(delegator, financeContractId).collect { GenericValue link ->
    GenericValue task = from('WorkEffort').where('workEffortId', link.workEffortId).queryOne()
    Map row = new LinkedHashMap(link.getAllFields())
    row.workEffortName = task?.workEffortName
    row.currentStatusId = task?.currentStatusId
    row.estimatedCompletionDate = task?.estimatedCompletionDate
    row.actualCompletionDate = task?.actualCompletionDate
    return row
}
// STEP L11: maintenance plans, schedule / results and the revenue / cost summary.
context.canAddMaintPlan = leaseAgreement.statusId in ['LEASEAGR_CONTRACTED', 'LEASEAGR_ACTIVE']
context.maintPlans = from('LeaseMaintPlan').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('maintPlanSeqId').queryList().collect { GenericValue p ->
    Map row = new LinkedHashMap(p.getAllFields())
    row.canEnd = p.thruDate == null && context.canAddMaintPlan
    return row
}
context.maintRecords = from('LeaseMaintRecord').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('scheduledDate', 'leaseMaintRecordId').queryList().collect { GenericValue r ->
    Map row = new LinkedHashMap(r.getAllFields())
    row.canComplete = r.statusId == 'LSMNT_SCHEDULED'
    row.scheduledDateText = r.scheduledDate?.toString()?.substring(0, 10)
    return row
}
context.scheduledMaintRecords = context.maintRecords.findAll { it.canComplete }
context.leasedAssets = context.assetLines.findAll { it.assetStatusId == 'LSAST_LEASED' }
context.maintMonthsAhead = LeaseMaintenanceServices.scheduleMonthsOf(delegator)
Map summary = dispatcher.runSync('getLeaseMaintenanceSummary', [leaseAgreementId: leaseAgreement.leaseAgreementId,
        userLogin: userLogin])
context.maintSummary = summary

// STEP L13: re-lease periods.
context.reLeases = from('LeaseReLease').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('reLeaseSeqId').queryList().collect { GenericValue r ->
    Map row = new LinkedHashMap(r.getAllFields())
    row.canBill = context.isActive && r.statusId == 'LSREL_CONTRACTED'
    row.canCancel = r.statusId == 'LSREL_CONTRACTED'
    return row
}
context.canCreateReLease = context.isActive && !context.isTransferLease && context.assetLines.every { it.assetStatusId == 'LSAST_LEASED' }

// STEP L14: early termination (the record, or a damages quote for the requested date).
java.sql.Timestamp terminationDate(Object v) {
    if (v instanceof java.sql.Timestamp) {
        return (java.sql.Timestamp) v
    }
    String s = v.toString().trim()
    return java.sql.Timestamp.valueOf(s.length() == 10 ? s + ' 00:00:00' : s)
}
context.leaseTermination = from('LeaseTermination').where('leaseAgreementId', leaseAgreement.leaseAgreementId).queryOne()
context.isTerminated = leaseAgreement.statusId == 'LEASEAGR_TERMINATED'
if (context.leaseTermination == null && context.isActive && parameters.terminationDate) {
    Map quote = dispatcher.runSync('calculateLeaseTerminationDamages', [leaseAgreementId: leaseAgreement.leaseAgreementId,
            terminationDate: terminationDate(parameters.terminationDate),
            userLogin: userLogin])
    context.terminationQuote = org.apache.ofbiz.service.ServiceUtil.isSuccess(quote) ? quote : null
}
// Assets of a terminated lease are recovered with the return form.
if (context.isTerminated) {
    context.assetLines.each { Map row -> row.canReturn = row.assetStatusId == 'LSAST_LEASED' }
}

// STEP L15: change of terms (history, and a quote for the requested values).
context.leaseModifications = from('LeaseModification').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('leaseModificationId').queryList()
context.canModify = context.isActive && context.reLeases.isEmpty()
if (context.canModify && (parameters.modNewTermMonths || parameters.modNewMonthlyLeaseAmount || parameters.modNewCalcInterestRate)) {
    Map quote = dispatcher.runSync('calculateLeaseModification', [leaseAgreementId: leaseAgreement.leaseAgreementId,
            newTermMonths: parameters.modNewTermMonths ? (parameters.modNewTermMonths as Long) : null,
            newMonthlyLeaseAmount: parameters.modNewMonthlyLeaseAmount ? new BigDecimal(parameters.modNewMonthlyLeaseAmount) : null,
            newCalcInterestRate: parameters.modNewCalcInterestRate ? new BigDecimal(parameters.modNewCalcInterestRate) : null,
            userLogin: userLogin])
    context.modificationQuote = org.apache.ofbiz.service.ServiceUtil.isSuccess(quote) ? quote : null
}

// STEP L15a: reversals (FINANCE_ADMIN; the services check whether the operation can still be reversed).
context.financeReversals = from('FinanceReversal').where('financeContractId', leaseAgreement.financeContractId)
        .orderBy('-financeReversalId').queryList()
context.canReverseAcceptance = context.isActive && context.leaseAcceptance != null
context.canReverseModification = context.isActive && context.leaseModifications.any { it.reversedDate == null }

// STEP L15c: advance lease payments and security deposits.
context.advanceReceipts = from('LeaseAdvanceReceipt').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('receiptDate', 'leaseAdvanceReceiptId').queryList()
context.canReceiveAdvance = leaseAgreement.statusId in ['LEASEAGR_CONTRACTED', 'LEASEAGR_ACTIVE']
context.canSettleAdvances = leaseAgreement.statusId in ['LEASEAGR_CONTRACTED', 'LEASEAGR_ACTIVE', 'LEASEAGR_TERMINATED'] &&
        org.apache.ofbiz.finance.lease.LeaseAdvanceServices.hasBalance(delegator, leaseAgreement.leaseAgreementId as String)

// STEP L15d: asset split and contract split (history of this agreement as the original or as a new agreement).
context.leaseAgreementSplits = from('LeaseAgreementSplit').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('newLeaseAgreementId').queryList() +
        from('LeaseAgreementSplit').where('newLeaseAgreementId', leaseAgreement.leaseAgreementId).queryList()
context.leaseAssetSplits = from('LeaseAssetSplit').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('leaseAssetSplitId').queryList()
context.canSplit = context.isActive && !context.reLeases.any { it.statusId != 'LSREL_CANCELLED' } &&
        !context.leaseModifications.any { it.reversedDate == null }
context.isCollectingOnly = leaseAgreement.statusId in ['LEASEAGR_TERMINATED', 'LEASEAGR_SPLIT']

// STEP L19a: vehicles (profile with a certificate) - VIN, latest certificate and odometer per asset line.
context.assetLines.each { Map row ->
    GenericValue profile = org.apache.ofbiz.finance.lease.LeaseVehicleServices.profile(delegator, row.fixedAssetTypeId as String)
    row.isVehicle = profile != null && profile.requiresRegistration == 'Y'
    if (row.isVehicle && row.fixedAssetId) {
        row.vin = from('FixedAssetIdent').where('fixedAssetId', row.fixedAssetId, 'fixedAssetIdentTypeId', 'VIN').queryOne()?.idValue
        GenericValue reg = org.apache.ofbiz.finance.lease.LeaseVehicleServices.latestRegistration(delegator, row.fixedAssetId as String)
        row.registrationNumber = reg?.registrationNumber
        row.inspectionThruDate = reg?.thruDate
        row.odometer = org.apache.ofbiz.finance.lease.LeaseVehicleServices.latestMeter(delegator, row.fixedAssetId as String)?.meterValue
    }
}
context.vehicleAssets = context.assetLines.findAll { it.isVehicle && it.fixedAssetId }
context.isVehicle = context.assetLines.any { it.isVehicle }
context.canRecordVehicle = leaseAgreement.statusId in ['LEASEAGR_CONTRACTED', 'LEASEAGR_ACTIVE', 'LEASEAGR_TERMINATED']
context.vehicleCertificates = context.vehicleAssets.collectMany { Map row ->
    from('FixedAssetRegistration').where('fixedAssetId', row.fixedAssetId).orderBy('-fromDate').queryList().collect { GenericValue r ->
        Map m = new LinkedHashMap(r.getAllFields())
        m.assetSeqId = row.assetSeqId
        return m
    }
}

// STEP L19b: ad-hoc charges and the charge hold of returned assets.
context.canCharge = org.apache.ofbiz.finance.lease.LeaseTerminationServices.isCollectible(leaseAgreement)
context.leaseCharges = from('LeaseCharge').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('chargeDate', 'leaseChargeId').queryList().collect { GenericValue c ->
    Map row = new LinkedHashMap(c.getAllFields())
    GenericValue invoice = c.invoiceId ? from('Invoice').where('invoiceId', c.invoiceId).queryOne() : null
    row.notApplied = invoice == null ? null : InvoiceWorker.getInvoiceNotApplied(invoice)
    row.canCancel = c.statusId == 'LSCHG_BILLED' && c.invoiceId &&
            from('PaymentApplication').where('invoiceId', c.invoiceId).queryCount() == 0
    return row
}
context.cancellableCharges = context.leaseCharges.findAll { it.canCancel }

// Invoices that can be chosen in the payment form: open installment, termination damages, ad-hoc charge and
// re-lease invoices (receiveLeasePayment applies to all of them).
List paymentInvoices = []
Closure financeLabel = { String key -> org.apache.ofbiz.base.util.UtilProperties.getMessage('FinanceUiLabels', key, locale) }
Closure addOpenInvoice = { String invoiceId, String label ->
    GenericValue invoice = invoiceId ? from('Invoice').where('invoiceId', invoiceId).queryOne() : null
    if (invoice != null && !(invoice.statusId in ['INVOICE_PAID', 'INVOICE_CANCELLED', 'INVOICE_WRITEOFF'])
            && InvoiceWorker.getInvoiceNotApplied(invoice).signum() > 0) {
        paymentInvoices << [invoiceId: invoiceId, description: label + ' ' + invoiceId + ' (' +
                InvoiceWorker.getInvoiceNotApplied(invoice).setScale(0, java.math.RoundingMode.HALF_UP).toPlainString() + ')']
    }
}
context.leaseInvoices.each { addOpenInvoice(it.invoiceId, '#' + it.installmentNumber) }
context.reLeases.each { addOpenInvoice(it.invoiceId, financeLabel('FinanceLeaseReLease') + ' #' + it.reLeaseSeqId) }
if (context.leaseTermination) {
    addOpenInvoice(context.leaseTermination.invoiceId, financeLabel('FinanceLeaseTerminationDamages'))
}
context.leaseCharges.each { addOpenInvoice(it.invoiceId, financeLabel('FinanceLeaseCharges') + ' ' + (it.description ?: '')) }
context.paymentInvoices = paymentInvoices

// STEP L19d: return settlement (excess mileage, open-end residual).
context.returnSettlements = from('LeaseVehicleReturnSettlement').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('assetSeqId').queryList()
Set settledSeqs = context.returnSettlements.collect { it.assetSeqId } as Set
context.unsettledReturns = context.canCharge && org.apache.ofbiz.finance.lease.LeaseVehicleServices.needsReturnSettlement(leaseAgreement)
        ? context.assetLines.findAll { (it.assetStatusId in ['LSAST_RETURNED', 'LSAST_DISPOSED']) && !settledSeqs.contains(it.assetSeqId) } : []

// STEP L19e: master (fleet) agreement of this lease (parent of its common ledger row).
GenericValue ownContract = from('FinanceContract').where('financeContractId', leaseAgreement.financeContractId).queryOne()
if (ownContract?.parentFinanceContractId) {
    GenericValue masterAgreement = from('LeaseMasterAgreement').where('financeContractId', ownContract.parentFinanceContractId).queryFirst()
    context.leaseMasterAgreementId = masterAgreement?.leaseMasterAgreementId
}

// STEP L19f: total loss (insurance proceeds).
context.isTotalLoss = context.leaseTermination?.terminationTypeEnumId == 'LSTT_TOTAL_LOSS'
context.insuranceClaims = from('LeaseInsuranceClaim').where('leaseAgreementId', leaseAgreement.leaseAgreementId)
        .orderBy('receiptDate', 'leaseInsuranceClaimId').queryList()