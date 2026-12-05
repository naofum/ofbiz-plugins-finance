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
package org.apache.ofbiz.finance.test

import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Timestamp
import java.time.LocalDate
import org.apache.ofbiz.accounting.invoice.InvoiceWorker
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.finance.common.FinanceInterestCalculator
import org.apache.ofbiz.finance.lease.LeaseContractAdapter
import org.apache.ofbiz.finance.lease.LeaseTaxHelper
import org.apache.ofbiz.service.GenericServiceException
import org.apache.ofbiz.service.ServiceUtil
import org.apache.ofbiz.service.testtools.OFBizTestCase

/**
 * STEP L19b: ad-hoc lease charges (SPEC_LEASE.md 21): billing with the account and tax of the charge type,
 * collection (payments, advance lease payments), delinquency rows, cancellation, and the charge hold of a
 * returned asset before the completion.
 *
 * USD lease product TEST_LEASEPROD_USD, a new lessee per test. GL: ancillary revenue 404300, advances paid 129500.
 */
class LeaseChargeTests extends OFBizTestCase {

    private static final BigDecimal COST = new BigDecimal('1000000.00')

    LeaseChargeTests(String name) {
        super(name)
    }

    private GenericValue admin() {
        return from('UserLogin').where('userLoginId', 'system').queryOne()
    }

    private static Timestamp ts(LocalDate d) {
        return Timestamp.valueOf(d.atStartOfDay())
    }

    private void ok(Map result) {
        assert ServiceUtil.isSuccess(result), ServiceUtil.getErrorMessage(result)
    }

    /** New lessee with a contracted lease; accepted on {@code start} when {@code accept}. */
    private String lease(GenericValue userLogin, LocalDate start, long termMonths, boolean accept = true) {
        String lessee = 'TEST_LSCHG_' + delegator.getNextSeqId('Party')
        delegator.create('Party', [partyId: lessee, partyTypeId: 'PARTY_GROUP'])
        delegator.create('PartyGroup', [partyId: lessee, groupName: 'Lease charge test lessee'])
        Map app = dispatcher.runSync('createLeaseApplication', [productId: 'TEST_LEASEPROD_USD', applicantPartyId: lessee,
                requestedTermMonths: termMonths, userLogin: userLogin])
        ok(app)
        String appId = app.leaseApplicationId
        ok(dispatcher.runSync('createLeaseApplicationAsset', [leaseApplicationId: appId, fixedAssetTypeId: 'EQUIPMENT',
                assetName: 'Machine', quantity: BigDecimal.ONE, estimatedAcquisitionCost: COST,
                supplierPartyId: 'TEST_LS_SUPPLIER1', userLogin: userLogin]))
        ok(dispatcher.runSync('setLeaseApplicationStatus', [leaseApplicationId: appId, statusId: 'LEASEAPP_SUBMITTED', userLogin: userLogin]))
        Map uw = dispatcher.runSync('createLeaseUnderwriting', [leaseApplicationId: appId, creditScore: 720L,
                approvedPrincipalAmount: COST, userLogin: userLogin])
        ok(uw)
        ok(dispatcher.runSync('setLoanUnderwritingStatus', [loanUnderwritingId: uw.loanUnderwritingId,
                statusId: 'LOANUW_APPROVED', userLogin: userLogin]))
        ok(dispatcher.runSync('setLeaseApplicationStatus', [leaseApplicationId: appId, statusId: 'LEASEAPP_APPROVED', userLogin: userLogin]))
        Map quote = dispatcher.runSync('createLeaseQuote', [leaseApplicationId: appId, termMonths: termMonths,
                leaseStartDate: ts(start), calcInterestRate: new BigDecimal('0.030000'), userLogin: userLogin])
        ok(quote)
        ['LEASEQT_PRESENTED', 'LEASEQT_ACCEPTED'].each { String s ->
            ok(dispatcher.runSync('setLeaseQuoteStatus', [leaseQuoteId: quote.leaseQuoteId, statusId: s, userLogin: userLogin]))
        }
        Map agreement = dispatcher.runSync('createLeaseAgreement', [leaseQuoteId: quote.leaseQuoteId,
                agreementDate: ts(start.minusDays(10)), userLogin: userLogin])
        ok(agreement)
        ok(dispatcher.runSync('recordLeaseAssetPurchase', [leaseAgreementId: agreement.leaseAgreementId, assetSeqId: '00001',
                purchaseDate: ts(start.minusDays(5)), userLogin: userLogin]))
        if (accept) {
            ok(dispatcher.runSync('acceptLeaseAgreement', [leaseAgreementId: agreement.leaseAgreementId,
                    acceptanceDate: ts(start), userLogin: userLogin]))
        }
        return agreement.leaseAgreementId
    }

    private Map charge(String agreementId, Map values, GenericValue userLogin) {
        return dispatcher.runSync('createLeaseCharge', [leaseAgreementId: agreementId, userLogin: userLogin] + values)
    }

    private Map balance(String agreementId, GenericValue userLogin) {
        Map result = dispatcher.runSync('getLeaseAgreementBalance', [leaseAgreementId: agreementId, userLogin: userLogin])
        ok(result)
        return result
    }

    /** Sum of the posted entries of the transactions of an invoice by "glAccountId:D|C". */
    private Map<String, BigDecimal> invoiceEntrySums(String invoiceId) {
        Map<String, BigDecimal> sums = [:]
        from('AcctgTrans').where('invoiceId', invoiceId).queryList().each { GenericValue t ->
            assert t.isPosted == 'Y'
            from('AcctgTransEntry').where('acctgTransId', t.acctgTransId).queryList().each { GenericValue e ->
                String key = e.glAccountId + ':' + e.debitCreditFlag
                sums[key] = (sums[key] ?: BigDecimal.ZERO).add(e.getBigDecimal('amount'))
            }
        }
        return sums
    }

    private BigDecimal notApplied(String invoiceId) {
        return InvoiceWorker.getInvoiceNotApplied(from('Invoice').where('invoiceId', invoiceId).queryOne())
    }

    // Billing: account and tax of the charge type (overridable), quantity x unit price, the collection status.
    void testChargeBillingAndCollection() {
        GenericValue userLogin = admin()
        LocalDate start = LocalDate.now().minusMonths(1).withDayOfMonth(1)
        String contracted = lease(userLogin, start, 24L, false)
        assert ServiceUtil.isError(charge(contracted, [leaseChargeTypeId: 'LSCHG_OTHER', amount: new BigDecimal('100')], userLogin))
        String agreementId = lease(userLogin, start, 24L)
        LocalDate chargeDay = LocalDate.now()

        // Restoration: taxable, revenue 404300, the tax rate of the charge date.
        Map restoration = charge(agreementId, [leaseChargeTypeId: 'LSCHG_RESTORATION', assetSeqId: '00001',
                quantity: new BigDecimal('3'), unitPrice: new BigDecimal('15000.00'), description: 'Scratches and dents',
                chargeDate: ts(chargeDay)], userLogin)
        ok(restoration)
        GenericValue agreement = from('LeaseAgreement').where('leaseAgreementId', agreementId).queryOne()
        BigDecimal rate = LeaseTaxHelper.resolveRate(delegator, agreement.productId, ts(chargeDay)).rate
        int scale = FinanceInterestCalculator.resolveScale('USD', delegator)
        RoundingMode mode = FinanceInterestCalculator.resolveRoundingMode('USD', delegator)
        BigDecimal amount = new BigDecimal('45000.00')
        BigDecimal tax = amount.multiply(rate).setScale(scale, mode)
        assert restoration.taxAmount.compareTo(tax) == 0
        assert restoration.totalAmount.compareTo(amount.add(tax)) == 0
        GenericValue c1 = from('LeaseCharge').where('leaseChargeId', restoration.leaseChargeId).queryOne()
        assert c1.statusId == 'LSCHG_BILLED' && c1.taxClassEnumId == 'LSTAX_TAXABLE' && c1.amount.compareTo(amount) == 0
        assert c1.dueDate == ts(chargeDay.plusDays(30))                         // lease.charge.due.days
        GenericValue invoice = from('Invoice').where('invoiceId', restoration.invoiceId).queryOne()
        assert invoice.statusId == 'INVOICE_READY' && invoice.partyId == agreement.lesseePartyId
        Map<String, BigDecimal> sums = invoiceEntrySums(restoration.invoiceId)
        assert sums['404300:C'].compareTo(amount) == 0
        assert sums.findAll { it.key.endsWith(':D') }.values().sum().compareTo(amount.add(tax)) == 0   // accounts receivable

        // Fine paid for the lessee: advances paid 129500, out of scope (no tax).
        Map fine = charge(agreementId, [leaseChargeTypeId: 'LSCHG_FINE', amount: new BigDecimal('18000'),
                description: 'Parking fine'], userLogin)
        ok(fine)
        assert fine.taxAmount.compareTo(BigDecimal.ZERO) == 0
        assert invoiceEntrySums(fine.invoiceId)['129500:C'].compareTo(new BigDecimal('18000')) == 0
        // Excess mileage made non-taxable for this charge (override of the default).
        Map km = charge(agreementId, [leaseChargeTypeId: 'LSCHG_EXCESS_KM', amount: new BigDecimal('5000'),
                taxClassEnumId: 'LSTAX_NONTAX'], userLogin)
        ok(km)
        assert km.taxAmount.compareTo(BigDecimal.ZERO) == 0

        // Invalid input.
        assert ServiceUtil.isError(charge(agreementId, [leaseChargeTypeId: 'NO_SUCH_TYPE', amount: BigDecimal.TEN], userLogin))
        assert ServiceUtil.isError(charge(agreementId, [leaseChargeTypeId: 'LSCHG_OTHER'], userLogin))
        assert ServiceUtil.isError(charge(agreementId, [leaseChargeTypeId: 'LSCHG_OTHER', amount: BigDecimal.TEN,
                taxClassEnumId: 'NO_SUCH_CLASS'], userLogin))
        assert ServiceUtil.isError(charge(agreementId, [leaseChargeTypeId: 'LSCHG_OTHER', amount: BigDecimal.TEN,
                chargeDate: ts(chargeDay), dueDate: ts(chargeDay.minusDays(1))], userLogin))

        // Collection status and payment (oldest due first: the installments, then the charges).
        Map bal = balance(agreementId, userLogin)
        BigDecimal charges = amount.add(tax).add(new BigDecimal('18000')).add(new BigDecimal('5000'))
        assert bal.billedChargeAmount.compareTo(amount.add(new BigDecimal('23000'))) == 0
        assert bal.billedChargeTaxAmount.compareTo(tax) == 0
        assert bal.collectedChargeAmount.compareTo(BigDecimal.ZERO) == 0
        BigDecimal unpaid = bal.unpaidBilledAmount
        assert unpaid.compareTo(charges) >= 0
        ok(dispatcher.runSync('receiveLeasePayment', [leaseAgreementId: agreementId, amount: unpaid, userLogin: userLogin]))
        bal = balance(agreementId, userLogin)
        assert bal.collectedChargeAmount.compareTo(charges) == 0
        assert bal.unpaidBilledAmount.compareTo(BigDecimal.ZERO) == 0
        assert from('Invoice').where('invoiceId', restoration.invoiceId).queryOne().statusId == 'INVOICE_PAID'
        // A charge with payments cannot be cancelled.
        assert ServiceUtil.isError(dispatcher.runSync('cancelLeaseCharge', [leaseChargeId: restoration.leaseChargeId,
                reason: 'Mistake', userLogin: userLogin]))

        // An advance lease payment (oldest first) is applied to a new charge.
        ok(dispatcher.runSync('receiveLeaseAdvance', [leaseAgreementId: agreementId, advanceTypeEnumId: 'LSADV_LEASE',
                amount: new BigDecimal('700.00'), userLogin: userLogin]))
        Map other = charge(agreementId, [leaseChargeTypeId: 'LSCHG_EXPENSE', amount: new BigDecimal('2000'),
                description: 'Toll charges'], userLogin)
        ok(other)
        assert notApplied(other.invoiceId).compareTo(new BigDecimal('1300.00')) == 0
    }

    // Cancellation of an unpaid charge: the invoice GL is reversed; reason required; once only.
    void testCancelUnpaidCharge() {
        GenericValue userLogin = admin()
        LocalDate start = LocalDate.now().minusMonths(1).withDayOfMonth(1)
        String agreementId = lease(userLogin, start, 24L)
        Map c = charge(agreementId, [leaseChargeTypeId: 'LSCHG_OTHER', amount: new BigDecimal('9000')], userLogin)
        ok(c)
        assert ServiceUtil.isError(dispatcher.runSync('cancelLeaseCharge', [leaseChargeId: c.leaseChargeId, reason: '  ',
                userLogin: userLogin]))
        boolean rejected
        try {
            rejected = ServiceUtil.isError(dispatcher.runSync('cancelLeaseCharge', [leaseChargeId: c.leaseChargeId,
                    userLogin: userLogin]))
        } catch (GenericServiceException e) {
            rejected = true                                                    // reason required (service validation)
        }
        assert rejected
        ok(dispatcher.runSync('cancelLeaseCharge', [leaseChargeId: c.leaseChargeId, reason: 'Wrong amount', userLogin: userLogin]))
        GenericValue charge = from('LeaseCharge').where('leaseChargeId', c.leaseChargeId).queryOne()
        assert charge.statusId == 'LSCHG_CANCELLED' && charge.cancelReason == 'Wrong amount' && charge.cancelledDate
        assert from('Invoice').where('invoiceId', c.invoiceId).queryOne().statusId == 'INVOICE_CANCELLED'
        Map<String, BigDecimal> sums = invoiceEntrySums(c.invoiceId)
        assert sums['404300:C'].compareTo(sums['404300:D']) == 0                // reversed
        assert ServiceUtil.isError(dispatcher.runSync('cancelLeaseCharge', [leaseChargeId: c.leaseChargeId,
                reason: 'Again', userLogin: userLogin]))
        Map bal = balance(agreementId, userLogin)
        assert bal.billedChargeAmount.compareTo(BigDecimal.ZERO) == 0           // cancelled charges are not billed
    }

    // Return with a charge hold: no completion until the restoration is billed and paid; delinquency rows.
    void testHoldUntilChargedAndDelinquency() {
        GenericValue userLogin = admin()
        LocalDate start = LocalDate.now().minusMonths(13).withDayOfMonth(1)
        String agreementId = lease(userLogin, start, 12L)
        ok(dispatcher.runSync('runLeaseMonthlyAccountingBatch', [leaseAgreementId: agreementId, userLogin: userLogin]))
        ok(dispatcher.runSync('receiveLeasePayment', [leaseAgreementId: agreementId,
                amount: balance(agreementId, userLogin).unpaidBilledAmount, userLogin: userLogin]))

        Map returned = dispatcher.runSync('returnLeaseAsset', [leaseAgreementId: agreementId, assetSeqId: '00001',
                holdForCharges: 'Y', userLogin: userLogin])
        ok(returned)
        assert returned.agreementCompleted == false
        assert from('LeaseAgreementAsset').where('leaseAgreementId', agreementId, 'assetSeqId', '00001').queryOne()
                .chargePendingFlag == 'Y'
        assert ServiceUtil.isError(dispatcher.runSync('completeLeaseAgreement', [leaseAgreementId: agreementId, userLogin: userLogin]))

        // Restoration billed with the release of the hold: still open (unpaid).
        LocalDate chargeDay = LocalDate.now().minusDays(40)
        Map c = charge(agreementId, [leaseChargeTypeId: 'LSCHG_RESTORATION', assetSeqId: '00001',
                amount: new BigDecimal('30000'), chargeDate: ts(chargeDay), releaseHold: 'Y'], userLogin)
        ok(c)
        assert c.agreementCompleted == false
        assert from('LeaseAgreementAsset').where('leaseAgreementId', agreementId, 'assetSeqId', '00001').queryOne()
                .chargePendingFlag == null
        GenericValue agreement = from('LeaseAgreement').where('leaseAgreementId', agreementId).queryOne()
        assert agreement.statusId == 'LEASEAGR_ACTIVE'

        // Overdue (due 10 days ago): a delinquency row in the component bucket (not in the late fee base).
        List<Map> rows = LeaseContractAdapter.overdueInstallments(delegator, agreement, ts(LocalDate.now()))
        Map row = rows.find { it.invoiceId == c.invoiceId }
        assert row != null
        assert row.componentAmount.compareTo(c.totalAmount) == 0
        assert row.principalAmount.signum() == 0 && row.interestAmount.signum() == 0 && row.taxAmount.signum() == 0
        def delinquency = new LeaseContractAdapter().computeDelinquency(delegator, agreement, ts(LocalDate.now()))
        assert delinquency.daysPastDue >= 10

        // Paid: the lease can be completed.
        ok(dispatcher.runSync('receiveLeasePayment', [leaseAgreementId: agreementId, amount: c.totalAmount, userLogin: userLogin]))
        Map completed = dispatcher.runSync('completeLeaseAgreement', [leaseAgreementId: agreementId, userLogin: userLogin])
        ok(completed)
        assert completed.agreementCompleted == true
        assert from('LeaseAgreement').where('leaseAgreementId', agreementId).queryOne().statusId == 'LEASEAGR_COMPLETED'
        assert ServiceUtil.isError(charge(agreementId, [leaseChargeTypeId: 'LSCHG_OTHER', amount: BigDecimal.TEN], userLogin))
    }

    // The hold can also be set and released by itself; releasing completes when everything is settled.
    void testSetAndReleaseHold() {
        GenericValue userLogin = admin()
        LocalDate start = LocalDate.now().minusMonths(13).withDayOfMonth(1)
        String agreementId = lease(userLogin, start, 12L)
        ok(dispatcher.runSync('runLeaseMonthlyAccountingBatch', [leaseAgreementId: agreementId, userLogin: userLogin]))
        ok(dispatcher.runSync('receiveLeasePayment', [leaseAgreementId: agreementId,
                amount: balance(agreementId, userLogin).unpaidBilledAmount, userLogin: userLogin]))
        ok(dispatcher.runSync('setLeaseChargeHold', [leaseAgreementId: agreementId, assetSeqId: '00001',
                chargePendingFlag: 'Y', userLogin: userLogin]))
        Map returned = dispatcher.runSync('returnLeaseAsset', [leaseAgreementId: agreementId, assetSeqId: '00001',
                userLogin: userLogin])
        ok(returned)
        assert returned.agreementCompleted == false
        Map released = dispatcher.runSync('setLeaseChargeHold', [leaseAgreementId: agreementId, assetSeqId: '00001',
                chargePendingFlag: 'N', userLogin: userLogin])
        ok(released)
        assert released.agreementCompleted == true                              // no charge needed after all
        assert from('LeaseAgreement').where('leaseAgreementId', agreementId).queryOne().statusId == 'LEASEAGR_COMPLETED'
    }
}
