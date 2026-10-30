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
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.service.ServiceUtil
import org.apache.ofbiz.service.testtools.OFBizTestCase

/**
 * Covers the loan rejection/cancellation transitions that are not part of the
 * happy-path lifecycle test.
 */
class LoanStatusTransitionTests extends OFBizTestCase {

    LoanStatusTransitionTests(String name) {
        super(name)
    }

    private GenericValue admin() {
        return from('UserLogin').where('userLoginId', 'system').queryOne()
    }

    private String createApplication(GenericValue userLogin) {
        Map result = dispatcher.runSync('createLoanApplication', [
                productId               : 'TEST_LOANPROD1',
                applicantPartyId        : 'TEST_BORROWER1',
                currencyUomId           : 'USD',
                requestedPrincipalAmount: new BigDecimal('10000.00'),
                requestedTermMonths     : 6L,
                userLogin               : userLogin])
        assert ServiceUtil.isSuccess(result)
        return result.loanApplicationId
    }

    private Map setApplicationStatus(String loanApplicationId, String statusId, GenericValue userLogin) {
        return dispatcher.runSync('setLoanApplicationStatus', [
                loanApplicationId: loanApplicationId, statusId: statusId, userLogin: userLogin])
    }

    private String createQuote(String loanApplicationId, GenericValue userLogin) {
        Map result = dispatcher.runSync('createLoanQuote', [
                loanApplicationId : loanApplicationId,
                principalAmount   : new BigDecimal('10000.00'),
                annualInterestRate: new BigDecimal('0.120000'),
                termMonths        : 6L,
                userLogin         : userLogin])
        assert ServiceUtil.isSuccess(result)
        return result.loanQuoteId
    }

    void testApplicationCancelFromReceived() {
        GenericValue userLogin = admin()
        String appId = createApplication(userLogin)

        assert ServiceUtil.isSuccess(setApplicationStatus(appId, 'LOANAPP_CANCELLED', userLogin))
        assert from('LoanApplication').where('loanApplicationId', appId).queryOne().statusId == 'LOANAPP_CANCELLED'
    }

    void testApplicationRejectAndCancelFromSubmitted() {
        GenericValue userLogin = admin()

        String rejectedId = createApplication(userLogin)
        assert ServiceUtil.isSuccess(setApplicationStatus(rejectedId, 'LOANAPP_SUBMITTED', userLogin))
        assert ServiceUtil.isSuccess(setApplicationStatus(rejectedId, 'LOANAPP_REJECTED', userLogin))
        assert from('LoanApplication').where('loanApplicationId', rejectedId).queryOne().statusId == 'LOANAPP_REJECTED'

        String cancelledId = createApplication(userLogin)
        assert ServiceUtil.isSuccess(setApplicationStatus(cancelledId, 'LOANAPP_SUBMITTED', userLogin))
        assert ServiceUtil.isSuccess(setApplicationStatus(cancelledId, 'LOANAPP_CANCELLED', userLogin))
        assert from('LoanApplication').where('loanApplicationId', cancelledId).queryOne().statusId == 'LOANAPP_CANCELLED'
    }

    void testApplicationRejectAfterApproval() {
        GenericValue userLogin = admin()
        String appId = createApplication(userLogin)

        assert ServiceUtil.isSuccess(setApplicationStatus(appId, 'LOANAPP_SUBMITTED', userLogin))
        assert ServiceUtil.isSuccess(setApplicationStatus(appId, 'LOANAPP_APPROVED', userLogin))
        assert ServiceUtil.isSuccess(setApplicationStatus(appId, 'LOANAPP_REJECTED', userLogin))
        assert from('LoanApplication').where('loanApplicationId', appId).queryOne().statusId == 'LOANAPP_REJECTED'
    }

    void testQuoteReject() {
        GenericValue userLogin = admin()
        String appId = createApplication(userLogin)
        assert ServiceUtil.isSuccess(setApplicationStatus(appId, 'LOANAPP_SUBMITTED', userLogin))
        assert ServiceUtil.isSuccess(setApplicationStatus(appId, 'LOANAPP_APPROVED', userLogin))
        String quoteId = createQuote(appId, userLogin)

        assert ServiceUtil.isSuccess(dispatcher.runSync('setLoanQuoteStatus', [
                loanQuoteId: quoteId, statusId: 'LOANQT_PRESENTED', userLogin: userLogin]))
        assert ServiceUtil.isSuccess(dispatcher.runSync('setLoanQuoteStatus', [
                loanQuoteId: quoteId, statusId: 'LOANQT_REJECTED', userLogin: userLogin]))
        assert from('LoanQuote').where('loanQuoteId', quoteId).queryOne().statusId == 'LOANQT_REJECTED'
    }

    void testUnderwritingReject() {
        GenericValue userLogin = admin()
        String appId = createApplication(userLogin)
        assert ServiceUtil.isSuccess(setApplicationStatus(appId, 'LOANAPP_SUBMITTED', userLogin))
        assert ServiceUtil.isSuccess(setApplicationStatus(appId, 'LOANAPP_APPROVED', userLogin))
        Map underwritten = dispatcher.runSync('createLoanUnderwriting', [
                loanApplicationId          : appId,
                statusId                   : 'LOANUW_IN_REVIEW',
                creditScore                : 600L,
                decision                   : 'PENDING',
                approvedPrincipalAmount    : new BigDecimal('10000.00'),
                approvedAnnualInterestRate : new BigDecimal('0.120000'),
                userLogin                  : userLogin])
        assert ServiceUtil.isSuccess(underwritten)

        assert ServiceUtil.isSuccess(dispatcher.runSync('setLoanUnderwritingStatus', [
                loanUnderwritingId: underwritten.loanUnderwritingId,
                statusId: 'LOANUW_REJECTED', userLogin: userLogin]))
        assert from('LoanUnderwriting').where('loanUnderwritingId', underwritten.loanUnderwritingId)
                .queryOne().statusId == 'LOANUW_REJECTED'
    }

    void testAgreementDraftCancel() {
        GenericValue userLogin = admin()
        String loanAgreementId = delegator.getNextSeqId('LoanAgreement')
        delegator.create('LoanAgreement', [
                loanAgreementId: loanAgreementId,
                statusId       : 'LOANAGR_DRAFT',
                borrowerPartyId: 'TEST_BORROWER1',
                currencyUomId  : 'USD',
                principalAmount: new BigDecimal('10000.00')])

        assert ServiceUtil.isSuccess(dispatcher.runSync('setLoanAgreementStatus', [
                loanAgreementId: loanAgreementId, statusId: 'LOANAGR_CANCELLED', userLogin: userLogin]))
        assert from('LoanAgreement').where('loanAgreementId', loanAgreementId)
                .queryOne().statusId == 'LOANAGR_CANCELLED'
    }
}
