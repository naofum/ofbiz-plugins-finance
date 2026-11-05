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

import groovy.json.JsonOutput

import org.apache.ofbiz.base.util.UtilDateTime
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.service.testtools.OFBizTestCase

/**
 * SEC-01 finance authorization matrix.
 *
 * The matrix covers critical finance services x five actors. Each combination
 * is evaluated through the finance permission service, so a missing or
 * incorrect SecurityGroupPermission makes an expected outcome fail.
 */
class FinanceAuthorizationTests extends OFBizTestCase {

    private static final List<Map<String, String>> SERVICES = [
            [id: 'createLoanApplication', permission: 'financeGenericPermission', action: 'CREATE'],
            [id: 'updateLoanApplication', permission: 'financeGenericPermission', action: 'UPDATE'],
            [id: 'deleteLoanApplication', permission: 'financeGenericPermission', action: 'DELETE'],
            [id: 'createLoanAgreement', permission: 'financeGenericPermission', action: 'CREATE'],
            [id: 'setLoanAgreementStatus', permission: 'financeGenericPermission', action: 'UPDATE'],
            [id: 'createLeaseAgreement', permission: 'financeGenericPermission', action: 'CREATE'],
            [id: 'createLoanInstallmentInvoice', permission: 'financeBillingPermission', action: 'CREATE'],
            [id: 'receiveLoanPayment', permission: 'financePaymentPermission', action: 'CREATE'],
            [id: 'runLoanMonthlyAccountingBatch', permission: 'financeAccountingPermission', action: 'CREATE'],
            [id: 'acceptLeaseAgreement', permission: 'financeAccountingPermission', action: 'CREATE'],
            [id: 'receiveLeasePayment', permission: 'financePaymentPermission', action: 'CREATE'],
            [id: 'reverseLeaseAcceptance', permission: 'financeAdminPermission', action: 'UPDATE']]

    private static final List<String> ROLES = [
            'SUPER', 'FINANCE_ACCOUNTING', 'FINANCE_BILLING', 'FINANCE_PAYMENT', 'NONE']

    FinanceAuthorizationTests(String name) {
        super(name)
    }

    private GenericValue newUser(String userLoginId, String groupId) {
        // Tests run against the shared default database. A previous interrupted run can
        // leave the fixed SEC01_* users behind (cleanAll only clears Derby data; the
        // PostgreSQL datasource is not cleaned), so make the fixture idempotent.
        from('UserLoginSecurityGroup').where('userLoginId', userLoginId).queryList().each { it.remove() }
        from('UserLogin').where('userLoginId', userLoginId).queryList().each { it.remove() }
        delegator.create('UserLogin', [userLoginId: userLoginId, enabled: 'Y', isSystem: 'N'])
        if (groupId != null) {
            delegator.create('UserLoginSecurityGroup', [
                    userLoginId: userLoginId,
                    groupId    : groupId,
                    fromDate   : UtilDateTime.nowTimestamp()])
        }
        return from('UserLogin').where('userLoginId', userLoginId).queryOne()
    }

    private boolean expectedAllowed(Map<String, String> service, String role) {
        if ('SUPER'.equals(role)) {
            return true
        }
        if ('FINANCE_ACCOUNTING'.equals(role)) {
            return 'financeAccountingPermission'.equals(service.permission)
        }
        if ('FINANCE_BILLING'.equals(role)) {
            return 'financeBillingPermission'.equals(service.permission)
        }
        if ('FINANCE_PAYMENT'.equals(role)) {
            return 'financePaymentPermission'.equals(service.permission)
        }
        return false
    }

    void testFinancePermissionMatrix() {
        Map<String, GenericValue> users = [:]
        ROLES.each { role ->
            users[role] = newUser('SEC01_' + role, 'NONE'.equals(role) ? null : role)
        }

        List<Map<String, Object>> endpoints = []
        SERVICES.each { service ->
            ROLES.each { role ->
                Map result = dispatcher.runSync(service.permission, [
                        mainAction: service.action,
                        userLogin : users[role]])
                boolean actual = Boolean.TRUE.equals(result.hasPermission)
                boolean expected = expectedAllowed(service, role)
                boolean passed = actual == expected
                endpoints << [
                        id             : service.id + '|' + role,
                        role           : role,
                        tested         : true,
                        passed         : passed,
                        expectedAllowed: expected,
                        actualAllowed  : actual,
                        note           : service.permission + ' ' + service.action
                                + ' expected=' + expected + ' actual=' + actual]
                assert passed
            }
        }

        File dir = new File(System.getProperty('qms.scan.dir', 'build/qms/scans'))
        assert dir.exists() || dir.mkdirs()
        new File(dir, 'finance-authz-matrix.json').text = JsonOutput.toJson(
                [schemaVersion: '1.0', endpoints: endpoints])
    }
}
