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
import java.sql.Timestamp
import java.time.LocalDate
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.finance.common.FinanceContractHelper
import org.apache.ofbiz.service.ServiceUtil
import org.apache.ofbiz.service.testtools.OFBizTestCase

/**
 * STEP L19e: master (fleet) agreements (SPEC_LEASE.md 21.10): the master's common ledger row, default terms of
 * the individual quotes, the link of the individual contracts, attaching an existing lease, the summary and closing.
 *
 * USD lease product TEST_LEASEPROD_USD, a new lessee per test.
 */
class LeaseFleetTests extends OFBizTestCase {

    private static final BigDecimal COST = new BigDecimal('2000000.00')

    LeaseFleetTests(String name) {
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

    private String newLessee() {
        String lessee = 'TEST_LSFLT_' + delegator.getNextSeqId('Party')
        delegator.create('Party', [partyId: lessee, partyTypeId: 'PARTY_GROUP'])
        delegator.create('PartyGroup', [partyId: lessee, groupName: 'Fleet test lessee'])
        return lessee
    }

    private Map application(String lessee, String masterId, GenericValue userLogin) {
        Map input = [productId: 'TEST_LEASEPROD_USD', applicantPartyId: lessee, requestedTermMonths: 36L, userLogin: userLogin]
        if (masterId != null) {
            input.leaseMasterAgreementId = masterId
        }
        return dispatcher.runSync('createLeaseApplication', input)
    }

    /** Contracted vehicle lease of the lessee (optionally under the master); returns the agreement id. */
    private String vehicleLease(String lessee, String masterId, LocalDate start, GenericValue userLogin, Map quoteExtra = [:]) {
        Map app = application(lessee, masterId, userLogin)
        ok(app)
        String appId = app.leaseApplicationId
        ok(dispatcher.runSync('createLeaseApplicationAsset', [leaseApplicationId: appId, fixedAssetTypeId: 'VEHICLE',
                assetName: 'Delivery van', quantity: BigDecimal.ONE, estimatedAcquisitionCost: COST,
                supplierPartyId: 'TEST_LS_SUPPLIER1', userLogin: userLogin]))
        ok(dispatcher.runSync('setLeaseApplicationStatus', [leaseApplicationId: appId, statusId: 'LEASEAPP_SUBMITTED', userLogin: userLogin]))
        Map uw = dispatcher.runSync('createLeaseUnderwriting', [leaseApplicationId: appId, creditScore: 720L,
                approvedPrincipalAmount: COST, userLogin: userLogin])
        ok(uw)
        ok(dispatcher.runSync('setLoanUnderwritingStatus', [loanUnderwritingId: uw.loanUnderwritingId,
                statusId: 'LOANUW_APPROVED', userLogin: userLogin]))
        ok(dispatcher.runSync('setLeaseApplicationStatus', [leaseApplicationId: appId, statusId: 'LEASEAPP_APPROVED', userLogin: userLogin]))
        Map quote = dispatcher.runSync('createLeaseQuote', [leaseApplicationId: appId, termMonths: 36L,
                leaseStartDate: ts(start), userLogin: userLogin] + quoteExtra)
        ok(quote)
        ['LEASEQT_PRESENTED', 'LEASEQT_ACCEPTED'].each { String s ->
            ok(dispatcher.runSync('setLeaseQuoteStatus', [leaseQuoteId: quote.leaseQuoteId, statusId: s, userLogin: userLogin]))
        }
        Map agreement = dispatcher.runSync('createLeaseAgreement', [leaseQuoteId: quote.leaseQuoteId,
                agreementDate: ts(start.minusDays(10)), userLogin: userLogin])
        ok(agreement)
        return agreement.leaseAgreementId
    }

    private GenericValue contractOf(String agreementId) {
        String id = from('LeaseAgreement').where('leaseAgreementId', agreementId).queryOne().financeContractId
        return from('FinanceContract').where('financeContractId', id).queryOne()
    }

    // Master: common ledger row, default terms of the quotes, link of the individual contracts, attach, summary, close.
    void testFleetMasterAgreement() {
        GenericValue userLogin = admin()
        String lessee = newLessee()
        Map created = dispatcher.runSync('createLeaseMasterAgreement', [lesseePartyId: lessee, productId: 'TEST_LEASEPROD_USD',
                description: 'Delivery fleet', calcInterestRate: new BigDecimal('0.040000'), residualSettlementEnumId: 'LSRS_OPEN',
                mileageLimitPerMonth: new BigDecimal('1500'), excessMileageRate: new BigDecimal('0.12'), userLogin: userLogin])
        ok(created)
        String masterId = created.leaseMasterAgreementId
        GenericValue masterContract = from('FinanceContract').where('financeContractId', created.financeContractId).queryOne()
        assert masterContract.contractTypeId == 'LEASE_MASTER' && masterContract.statusId == 'FINCTR_ACTIVE'
        assert masterContract.principalAmount.compareTo(BigDecimal.ZERO) == 0
        assert from('FinanceContractParty').where('financeContractId', created.financeContractId).queryList()
                .collect { it.roleTypeId } as Set == ['FIN_LESSEE', 'FIN_LESSOR'] as Set
        assert ServiceUtil.isError(dispatcher.runSync('createLeaseMasterAgreement', [lesseePartyId: lessee,
                productId: 'TEST_LOANPROD1', userLogin: userLogin]))                // not a lease product

        // Another lessee cannot apply under this master.
        assert ServiceUtil.isError(application(newLessee(), masterId, userLogin))

        // Individual leases: the master's terms are the quote defaults (a quote can override them).
        LocalDate start = LocalDate.of(2026, 4, 1)
        String first = vehicleLease(lessee, masterId, start, userLogin)
        GenericValue a1 = from('LeaseAgreement').where('leaseAgreementId', first).queryOne()
        assert a1.calcInterestRate.compareTo(new BigDecimal('0.040000')) == 0
        assert a1.residualSettlementEnumId == 'LSRS_OPEN'
        assert a1.mileageLimitPerMonth.compareTo(new BigDecimal('1500')) == 0
        assert a1.excessMileageRate.compareTo(new BigDecimal('0.12')) == 0
        assert contractOf(first).parentFinanceContractId == created.financeContractId
        String second = vehicleLease(lessee, masterId, start, userLogin, [calcInterestRate: new BigDecimal('0.030000'),
                residualSettlementEnumId: 'LSRS_CLOSED'])
        GenericValue a2 = from('LeaseAgreement').where('leaseAgreementId', second).queryOne()
        assert a2.calcInterestRate.compareTo(new BigDecimal('0.030000')) == 0 && a2.residualSettlementEnumId == 'LSRS_CLOSED'
        assert a2.mileageLimitPerMonth.compareTo(new BigDecimal('1500')) == 0                   // still the master's

        // An existing lease of the lessee can be attached; another lessee's cannot.
        String existing = vehicleLease(lessee, null, start, userLogin, [calcInterestRate: new BigDecimal('0.030000')])
        assert contractOf(existing).parentFinanceContractId == null
        ok(dispatcher.runSync('attachLeaseToMaster', [leaseMasterAgreementId: masterId, leaseAgreementId: existing, userLogin: userLogin]))
        assert contractOf(existing).parentFinanceContractId == created.financeContractId
        String other = vehicleLease(newLessee(), null, start, userLogin, [calcInterestRate: new BigDecimal('0.030000')])
        assert ServiceUtil.isError(dispatcher.runSync('attachLeaseToMaster', [leaseMasterAgreementId: masterId,
                leaseAgreementId: other, userLogin: userLogin]))

        // Billing stays per lease; the master shows the totals.
        GenericValue fixedAssetHolder = from('LeaseAgreementAsset').where('leaseAgreementId', first, 'assetSeqId', '00001').queryOne()
        ok(dispatcher.runSync('recordLeaseAssetPurchase', [leaseAgreementId: first, assetSeqId: '00001',
                purchaseDate: ts(start.minusDays(5)), userLogin: userLogin]))
        ok(dispatcher.runSync('recordLeaseVehicleRegistration', [leaseAgreementId: first, assetSeqId: '00001',
                vin: 'VIN-FLEET-1', registrationNumber: 'Koto 100 su 12-34', inspectionFromDate: ts(start.minusDays(3)),
                inspectionThruDate: ts(start.plusYears(3)), userLogin: userLogin]))
        ok(dispatcher.runSync('acceptLeaseAgreement', [leaseAgreementId: first, acceptanceDate: ts(start), userLogin: userLogin]))
        Map bill = dispatcher.runSync('createLeaseInstallmentInvoice', [leaseAgreementId: first, installmentNumber: 1L,
                userLogin: userLogin])
        ok(bill)
        Map summary = dispatcher.runSync('getLeaseMasterAgreementSummary', [leaseMasterAgreementId: masterId, userLogin: userLogin])
        ok(summary)
        assert summary.agreementCount == 3L && summary.openAgreementCount == 3L
        BigDecimal monthly = [first, second, existing].collect { from('LeaseAgreement').where('leaseAgreementId', it).queryOne()
                .monthlyLeaseAmount }.inject(BigDecimal.ZERO) { x, y -> x.add(y) }
        assert summary.monthlyLeaseAmount.compareTo(monthly) == 0
        assert summary.billedAmount.compareTo(bill.billedAmount) == 0
        assert summary.unpaidBilledAmount.compareTo(bill.billedAmount) == 0
        assert summary.openAcquisitionCost.compareTo(COST.multiply(new BigDecimal('3'))) == 0
        Map row = summary.agreements.find { it.leaseAgreementId == first }
        assert row.registrationNumbers == 'Koto 100 su 12-34' && row.inspectionThruDate == ts(start.plusYears(3))
        assert fixedAssetHolder != null

        // The master adds nothing to the credit exposure (principal 0).
        BigDecimal exposure = FinanceContractHelper.sumExposurePrincipal(delegator, lessee)
        assert exposure.compareTo(COST.multiply(new BigDecimal('3'))) == 0

        // Closing: no new individual leases; the existing ones continue.
        ok(dispatcher.runSync('closeLeaseMasterAgreement', [leaseMasterAgreementId: masterId, userLogin: userLogin]))
        assert from('LeaseMasterAgreement').where('leaseMasterAgreementId', masterId).queryOne().statusId == 'LSMA_CLOSED'
        assert from('FinanceContract').where('financeContractId', created.financeContractId).queryOne().statusId == 'FINCTR_COMPLETED'
        assert ServiceUtil.isError(application(lessee, masterId, userLogin))
        assert ServiceUtil.isError(dispatcher.runSync('closeLeaseMasterAgreement', [leaseMasterAgreementId: masterId, userLogin: userLogin]))
        assert from('LeaseAgreement').where('leaseAgreementId', first).queryOne().statusId == 'LEASEAGR_ACTIVE'
    }
}
