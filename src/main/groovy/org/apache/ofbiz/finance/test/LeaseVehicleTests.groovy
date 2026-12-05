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
import org.apache.ofbiz.finance.lease.LeaseVehicleServices
import org.apache.ofbiz.finance.lease.LeasePublicChargeServices
import org.apache.ofbiz.service.ServiceUtil
import org.apache.ofbiz.service.testtools.OFBizTestCase

/**
 * STEP L19a: vehicles of an auto lease (SPEC_LEASE.md 21): VIN and inspection certificate required at the
 * acceptance, inspection tasks (FINWE_INSPECTION), recording an inspection, odometer readings.
 *
 * USD lease product TEST_LEASEPROD_USD (no asset type restriction), a new lessee per test.
 */
class LeaseVehicleTests extends OFBizTestCase {

    private static final BigDecimal COST = new BigDecimal('3000000.00')

    LeaseVehicleTests(String name) {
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

    /** New lessee with a contracted lease of one asset, purchased; returns the agreement id. */
    private String contractedLease(GenericValue userLogin, LocalDate start, long termMonths, String fixedAssetTypeId = 'VEHICLE',
            List components = null) {
        String lessee = 'TEST_LSVEH_' + delegator.getNextSeqId('Party')
        delegator.create('Party', [partyId: lessee, partyTypeId: 'PARTY_GROUP'])
        delegator.create('PartyGroup', [partyId: lessee, groupName: 'Vehicle lease test lessee'])
        Map app = dispatcher.runSync('createLeaseApplication', [productId: 'TEST_LEASEPROD_USD', applicantPartyId: lessee,
                requestedTermMonths: termMonths, userLogin: userLogin])
        ok(app)
        String appId = app.leaseApplicationId
        ok(dispatcher.runSync('createLeaseApplicationAsset', [leaseApplicationId: appId, fixedAssetTypeId: fixedAssetTypeId,
                assetName: 'Passenger car', quantity: BigDecimal.ONE, estimatedAcquisitionCost: COST,
                supplierPartyId: 'TEST_LS_SUPPLIER1', userLogin: userLogin]))
        ok(dispatcher.runSync('setLeaseApplicationStatus', [leaseApplicationId: appId, statusId: 'LEASEAPP_SUBMITTED', userLogin: userLogin]))
        Map uw = dispatcher.runSync('createLeaseUnderwriting', [leaseApplicationId: appId, creditScore: 720L,
                approvedPrincipalAmount: COST, userLogin: userLogin])
        ok(uw)
        ok(dispatcher.runSync('setLoanUnderwritingStatus', [loanUnderwritingId: uw.loanUnderwritingId,
                statusId: 'LOANUW_APPROVED', userLogin: userLogin]))
        ok(dispatcher.runSync('setLeaseApplicationStatus', [leaseApplicationId: appId, statusId: 'LEASEAPP_APPROVED', userLogin: userLogin]))
        Map quote = dispatcher.runSync('createLeaseQuote', [leaseApplicationId: appId, termMonths: termMonths,
                leaseStartDate: ts(start), calcInterestRate: new BigDecimal('0.030000'), userLogin: userLogin]
                + (components == null ? [:] : [components: components]))
        ok(quote)
        ['LEASEQT_PRESENTED', 'LEASEQT_ACCEPTED'].each { String s ->
            ok(dispatcher.runSync('setLeaseQuoteStatus', [leaseQuoteId: quote.leaseQuoteId, statusId: s, userLogin: userLogin]))
        }
        Map agreement = dispatcher.runSync('createLeaseAgreement', [leaseQuoteId: quote.leaseQuoteId,
                agreementDate: ts(start.minusDays(10)), userLogin: userLogin])
        ok(agreement)
        ok(dispatcher.runSync('recordLeaseAssetPurchase', [leaseAgreementId: agreement.leaseAgreementId, assetSeqId: '00001',
                purchaseDate: ts(start.minusDays(5)), userLogin: userLogin]))
        return agreement.leaseAgreementId
    }

    private Map accept(String agreementId, LocalDate start, GenericValue userLogin) {
        return dispatcher.runSync('acceptLeaseAgreement', [leaseAgreementId: agreementId, acceptanceDate: ts(start),
                userLogin: userLogin])
    }

    private Map register(String agreementId, Map values, GenericValue userLogin) {
        return dispatcher.runSync('recordLeaseVehicleRegistration', [leaseAgreementId: agreementId, assetSeqId: '00001',
                userLogin: userLogin] + values)
    }

    private String fixedAssetOf(String agreementId) {
        return from('LeaseAgreementAsset').where('leaseAgreementId', agreementId, 'assetSeqId', '00001').queryOne().fixedAssetId
    }

    private List<GenericValue> inspectionTasks(String agreementId) {
        String contractId = from('LeaseAgreement').where('leaseAgreementId', agreementId).queryOne().financeContractId
        return from('FinanceContractWorkEffort').where('financeContractId', contractId,
                'financeWorkTypeEnumId', 'FINWE_INSPECTION').queryList()
    }

    // Acceptance needs the VIN and a certificate valid on the acceptance date; other asset types are unchanged.
    void testAcceptanceRequiresIdentification() {
        GenericValue userLogin = admin()
        LocalDate start = LocalDate.of(2026, 4, 1)
        String agreementId = contractedLease(userLogin, start, 36L)
        String fixedAssetId = fixedAssetOf(agreementId)
        assert LeaseVehicleServices.profile(delegator, 'VEHICLE').requiresRegistration == 'Y'
        assert LeaseVehicleServices.profile(delegator, 'EQUIPMENT') == null

        Map noVin = accept(agreementId, start, userLogin)
        assert ServiceUtil.isError(noVin)
        assert ServiceUtil.getErrorMessage(noVin).contains('VIN')
        ok(register(agreementId, [vin: 'JTDBR32E720012345'], userLogin))
        assert from('FixedAssetIdent').where('fixedAssetId', fixedAssetId, 'fixedAssetIdentTypeId', 'VIN').queryOne()
                .idValue == 'JTDBR32E720012345'
        assert ServiceUtil.isError(accept(agreementId, start, userLogin))     // no certificate yet

        // Invalid certificates.
        assert ServiceUtil.isError(register(agreementId, [registrationNumber: 'Shinagawa 300 a 12-34'], userLogin))
        assert ServiceUtil.isError(register(agreementId, [inspectionFromDate: ts(start), inspectionThruDate: ts(start)], userLogin))
        // A certificate that expired before the acceptance is not enough.
        ok(register(agreementId, [registrationNumber: 'Shinagawa 300 a 12-34', inspectionFromDate: ts(start.minusYears(3)),
                inspectionThruDate: ts(start.minusDays(1))], userLogin))
        assert ServiceUtil.isError(accept(agreementId, start, userLogin))
        ok(register(agreementId, [inspectionFromDate: ts(start.minusDays(3)), inspectionThruDate: ts(start.plusYears(3))], userLogin))
        GenericValue reg = LeaseVehicleServices.latestRegistration(delegator, fixedAssetId)
        assert reg.registrationNumber == 'Shinagawa 300 a 12-34'                 // carried over
        assert reg.thruDate == ts(start.plusYears(3))
        // Older than the latest certificate: rejected.
        assert ServiceUtil.isError(register(agreementId, [inspectionFromDate: ts(start.minusYears(4)),
                inspectionThruDate: ts(start.minusYears(1))], userLogin))
        ok(accept(agreementId, start, userLogin))
        assert from('LeaseAgreement').where('leaseAgreementId', agreementId).queryOne().statusId == 'LEASEAGR_ACTIVE'

        // A child type of VEHICLE uses the VEHICLE profile.
        String truck = 'TEST_TRUCK_' + delegator.getNextSeqId('FixedAssetType')
        delegator.create('FixedAssetType', [fixedAssetTypeId: truck, parentTypeId: 'VEHICLE', description: 'Test truck'])
        assert LeaseVehicleServices.profile(delegator, truck).fixedAssetTypeId == 'VEHICLE'

        // Not a vehicle: no requirement.
        String equipment = contractedLease(userLogin, start, 36L, 'EQUIPMENT')
        ok(accept(equipment, start, userLogin))
    }

    // Inspection tasks: within the days ahead, once per expiry, not after the lease end; the inspection completes it.
    void testInspectionTaskAndRecord() {
        GenericValue userLogin = admin()
        LocalDate start = LocalDate.of(2026, 4, 1)
        String agreementId = contractedLease(userLogin, start, 48L)
        String fixedAssetId = fixedAssetOf(agreementId)
        LocalDate expiry = LocalDate.of(2027, 3, 31)
        ok(register(agreementId, [vin: 'VIN-INSP-1', registrationNumber: 'Nerima 500 b 56-78',
                inspectionFromDate: ts(start.minusDays(2)), inspectionThruDate: ts(expiry)], userLogin))
        ok(accept(agreementId, start, userLogin))

        // 61 days before the expiry: nothing yet; 60 days: one task; again: no second task.
        Map batch = dispatcher.runSync('runLeaseVehicleInspectionBatch', [leaseAgreementId: agreementId,
                processingDate: ts(expiry.minusDays(61)), userLogin: userLogin])
        ok(batch)
        assert batch.createdCount == 0L
        batch = dispatcher.runSync('runLeaseVehicleInspectionBatch', [leaseAgreementId: agreementId,
                processingDate: ts(expiry.minusDays(60)), userLogin: userLogin])
        ok(batch)
        assert batch.createdCount == 1L
        ok(dispatcher.runSync('runLeaseVehicleInspectionBatch', [leaseAgreementId: agreementId,
                processingDate: ts(expiry.minusDays(10)), userLogin: userLogin]))
        List<GenericValue> tasks = inspectionTasks(agreementId)
        assert tasks.size() == 1
        assert tasks[0].triggerKey == '00001/2027-03-31'
        GenericValue task = from('WorkEffort').where('workEffortId', tasks[0].workEffortId).queryOne()
        assert task.currentStatusId == 'CAL_NEEDS_ACTION'
        assert task.estimatedCompletionDate == ts(expiry)

        // Odometer readings may not decrease.
        ok(dispatcher.runSync('recordLeaseAssetMeter', [leaseAgreementId: agreementId, assetSeqId: '00001',
                meterValue: new BigDecimal('12000'), readingDate: ts(LocalDate.of(2027, 1, 10)), userLogin: userLogin]))
        assert ServiceUtil.isError(dispatcher.runSync('recordLeaseAssetMeter', [leaseAgreementId: agreementId, assetSeqId: '00001',
                meterValue: new BigDecimal('11000'), readingDate: ts(LocalDate.of(2027, 2, 10)), userLogin: userLogin]))
        assert ServiceUtil.isError(dispatcher.runSync('recordLeaseAssetMeter', [leaseAgreementId: agreementId, assetSeqId: '00001',
                meterValue: new BigDecimal('-1'), userLogin: userLogin]))

        // The inspection: new certificate (2 years), odometer, the task completed.
        LocalDate inspected = LocalDate.of(2027, 3, 20)
        LocalDate newExpiry = LocalDate.of(2029, 3, 31)
        Map rec = dispatcher.runSync('recordLeaseVehicleInspection', [leaseAgreementId: agreementId, assetSeqId: '00001',
                inspectionDate: ts(inspected), inspectionThruDate: ts(newExpiry), meterValue: new BigDecimal('15500'),
                userLogin: userLogin])
        ok(rec)
        assert rec.workEffortId == tasks[0].workEffortId
        task.refresh()
        assert task.currentStatusId == 'CAL_COMPLETED'
        GenericValue reg = LeaseVehicleServices.latestRegistration(delegator, fixedAssetId)
        assert reg.fromDate == ts(inspected) && reg.thruDate == ts(newExpiry)
        assert reg.registrationNumber == 'Nerima 500 b 56-78'
        assert from('FixedAssetRegistration').where('fixedAssetId', fixedAssetId).queryCount() == 2   // history kept
        GenericValue meter = LeaseVehicleServices.latestMeter(delegator, fixedAssetId)
        assert meter.meterValue.compareTo(new BigDecimal('15500')) == 0
        assert meter.workEffortId == rec.workEffortId
        boolean rejected
        try {
            rejected = ServiceUtil.isError(dispatcher.runSync('recordLeaseVehicleInspection', [leaseAgreementId: agreementId,
                    assetSeqId: '00001', inspectionDate: ts(inspected), userLogin: userLogin]))
        } catch (org.apache.ofbiz.service.GenericServiceException e) {
            rejected = true                                                    // expiry required (service validation)
        }
        assert rejected

        // The next certificate (2029-03-31) is within the lease (ends 2030-03-31): a new task for it.
        ok(dispatcher.runSync('runLeaseVehicleInspectionBatch', [leaseAgreementId: agreementId,
                processingDate: ts(newExpiry.minusDays(30)), userLogin: userLogin]))
        assert inspectionTasks(agreementId).size() == 2
    }

    // A certificate expiring after the lease end needs no inspection task.
    void testNoTaskAfterLeaseEnd() {
        GenericValue userLogin = admin()
        LocalDate start = LocalDate.of(2026, 4, 1)
        String agreementId = contractedLease(userLogin, start, 12L)            // ends 2027-03-31
        ok(register(agreementId, [vin: 'VIN-END-1', registrationNumber: 'Adachi 300 c 90-12',
                inspectionFromDate: ts(start), inspectionThruDate: ts(LocalDate.of(2029, 3, 31))], userLogin))
        ok(accept(agreementId, start, userLogin))
        Map batch = dispatcher.runSync('runLeaseVehicleInspectionBatch', [leaseAgreementId: agreementId,
                processingDate: ts(LocalDate.of(2029, 3, 1)), userLogin: userLogin])
        ok(batch)
        assert batch.createdCount == 0L
        assert inspectionTasks(agreementId).isEmpty()
    }

    // STEP L19c: default consumption tax class of the statutory cost / insurance components.
    void testComponentDefaultTaxClass() {
        GenericValue userLogin = admin()
        String agreementId = contractedLease(userLogin, LocalDate.of(2026, 4, 1), 36L, 'VEHICLE', [
                [componentTypeEnumId: 'LSCMP_AUTO_TAX', monthlyAmount: new BigDecimal('2500')],
                [componentTypeEnumId: 'LSCMP_WEIGHT_TAX', monthlyAmount: new BigDecimal('1000')],
                [componentTypeEnumId: 'LSCMP_CALI', monthlyAmount: new BigDecimal('600')],
                [componentTypeEnumId: 'LSCMP_INSURANCE', monthlyAmount: new BigDecimal('4000')],
                [componentTypeEnumId: 'LSCMP_WEIGHT_TAX', monthlyAmount: new BigDecimal('100'), taxClassEnumId: 'LSTAX_TAXABLE']])
        String quoteId = from('LeaseAgreement').where('leaseAgreementId', agreementId).queryOne().leaseQuoteId
        Map<String, String> classes = [:]
        from('LeaseQuoteComponent').where('leaseQuoteId', quoteId).orderBy('componentSeqId').queryList().each { GenericValue c ->
            classes[c.componentSeqId] = c.taxClassEnumId
        }
        assert classes == ['00001': 'LSTAX_TAXABLE', '00002': 'LSTAX_NONTAX', '00003': 'LSTAX_NONTAX',
                           '00004': 'LSTAX_TAXABLE', '00005': 'LSTAX_TAXABLE']
        // Out of scope: no consumption tax on the rows.
        from('LeasePaymentScheduleComp').where('leaseQuoteId', quoteId, 'componentSeqId', '00002').queryList().each { GenericValue r ->
            assert (r.taxAmount ?: BigDecimal.ZERO).signum() == 0
        }
        assert from('LeasePaymentScheduleComp').where('leaseQuoteId', quoteId, 'componentSeqId', '00001').queryList()
                .every { (it.taxAmount ?: BigDecimal.ZERO).signum() > 0 }
    }

    // STEP L19c: the weight tax is paid at each inspection for the certificate years (not declared yearly).
    void testWeightTaxAtInspection() {
        GenericValue userLogin = admin()
        LocalDate start = LocalDate.of(2026, 4, 1)
        String agreementId = contractedLease(userLogin, start, 48L)
        ok(register(agreementId, [vin: 'VIN-WT-1', registrationNumber: 'Shinagawa 500 d 11-22',
                inspectionFromDate: ts(start.minusDays(2)), inspectionThruDate: ts(LocalDate.of(2027, 3, 31))], userLogin))
        ok(accept(agreementId, start, userLogin))
        ok(dispatcher.runSync('setLeaseAssetPublicChargeAttributes', [leaseAgreementId: agreementId, assetSeqId: '00001',
                publicChargeTypeId: 'LSPC_WEIGHT_TAX', rateClassCode: 'PASS_W1500', userLogin: userLogin]))
        String fixedAssetId = fixedAssetOf(agreementId)

        // Not part of the yearly declaration any more.
        Map gen = dispatcher.runSync('generateLeasePublicChargeDeclarations', [taxYear: 2027L,
                publicChargeTypeId: 'LSPC_WEIGHT_TAX', userLogin: userLogin])
        ok(gen)
        assert gen.createdCount == 0L
        assert LeasePublicChargeServices.certificateYears(ts(LocalDate.of(2027, 3, 20)), ts(LocalDate.of(2029, 3, 31))) == 2

        // Inspection: 2 years x 12,300 = 24,600, booked at once.
        Map rec = dispatcher.runSync('recordLeaseVehicleInspection', [leaseAgreementId: agreementId, assetSeqId: '00001',
                inspectionDate: ts(LocalDate.of(2027, 3, 20)), inspectionThruDate: ts(LocalDate.of(2029, 3, 31)), userLogin: userLogin])
        ok(rec)
        assert rec.leasePublicChargeDeclIds.size() == 1
        GenericValue decl = from('LeasePublicChargeDecl').where('leasePublicChargeDeclId', rec.leasePublicChargeDeclIds[0]).queryOne()
        assert decl.publicChargeTypeId == 'LSPC_WEIGHT_TAX' && decl.jurisdictionGeoId == 'JPN' && decl.taxYear == 2027L
        assert decl.taxAmount.compareTo(new BigDecimal('24600')) == 0
        assert decl.statusId == 'LEASE_PCHG_PAID'
        GenericValue line = from('LeasePublicChargeDeclAsset').where('leasePublicChargeDeclId', decl.leasePublicChargeDeclId,
                'fixedAssetId', fixedAssetId).queryOne()
        assert line.rateClassCode == 'PASS_W1500' && line.unitAmount.compareTo(new BigDecimal('12300')) == 0
        GenericValue payment = from('LeasePublicChargePayment').where('leasePublicChargeDeclId', decl.leasePublicChargeDeclId).queryOne()
        assert payment.paymentDate == ts(LocalDate.of(2027, 3, 20))
        BigDecimal debit = from('AcctgTransEntry').where('acctgTransId', payment.acctgTransId, 'glAccountId', '601500',
                'debitCreditFlag', 'D').queryList().inject(BigDecimal.ZERO) { a, e -> a.add(e.amount) }
        assert debit.compareTo(new BigDecimal('24600')) == 0

        // Next inspection with the amount actually paid, declared only (paid later).
        Map next = dispatcher.runSync('recordLeaseVehicleInspection', [leaseAgreementId: agreementId, assetSeqId: '00001',
                inspectionDate: ts(LocalDate.of(2029, 3, 18)), inspectionThruDate: ts(LocalDate.of(2031, 3, 31)),
                weightTaxAmount: new BigDecimal('16400'), payWeightTax: 'N', userLogin: userLogin])
        ok(next)
        GenericValue decl2 = from('LeasePublicChargeDecl').where('leasePublicChargeDeclId', next.leasePublicChargeDeclIds[0]).queryOne()
        assert decl2.taxAmount.compareTo(new BigDecimal('16400')) == 0 && decl2.statusId == 'LEASE_PCHG_GENERATED'
        ok(dispatcher.runSync('recordLeasePublicChargePayment', [leasePublicChargeDeclId: decl2.leasePublicChargeDeclId,
                userLogin: userLogin]))
    }
}