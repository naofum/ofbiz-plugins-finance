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
import java.math.RoundingMode
import java.time.Instant

import groovy.json.JsonOutput
import org.apache.ofbiz.finance.lease.LeaseCalculator
import org.apache.ofbiz.finance.lease.LeaseTaxHelper
import org.apache.ofbiz.service.testtools.OFBizTestCase

/**
 * FS-05 deterministic property tests for amount, tax and rounding invariants.
 * Generates 10,000 cases and writes runtime/qms/property-tests.json for QMS.
 */
class FinancePropertyTests extends OFBizTestCase {

    private static final int SEED = 20261030
    private static final int TOTAL_CASES = 10000

    FinancePropertyTests(String name) {
        super(name)
    }

    void testAmountTaxAndRoundingProperties() {
        Random random = new Random(SEED)
        List<Map<String, Object>> failures = []
        Map<String, int[]> counts = new LinkedHashMap<>()
        try {
            runProperty('LEASE_RATE_FACTOR', 3334, random, counts, failures) { int n, Random r ->
                BigDecimal scale = r.nextBoolean() ? 2 : 0
                int term = 1 + r.nextInt(120)
                BigDecimal cost = BigDecimal.valueOf(1_000_000L + r.nextInt(9_000_000), scale.intValue())
                BigDecimal residualRate = BigDecimal.valueOf(r.nextInt(3001), 4)
                BigDecimal residual = cost.multiply(residualRate).setScale(scale.intValue(), RoundingMode.HALF_UP)
                BigDecimal taxRate = BigDecimal.valueOf(r.nextInt(2001), 4)
                BigDecimal annualRate = BigDecimal.valueOf(r.nextInt(2001), 4)
                boolean advance = r.nextBoolean()
                BigDecimal factor = annuityFactor(cost, residual, annualRate, term, advance)

                LeaseCalculator.Result result = LeaseCalculator.calculate(new LeaseCalculator.Input()
                        .acquisitionCost(cost).residualValue(residual).termMonths(term)
                        .advance(advance).monthlyRateFactor(factor).taxRate(taxRate)
                        .currencyRounding(scale.intValue(), RoundingMode.HALF_UP))
                assertLeaseInvariants(result, cost, residual, term)
            }

            runProperty('LEASE_INTEREST_RATE', 3333, random, counts, failures) { int n, Random r ->
                int scale = r.nextBoolean() ? 2 : 0
                int term = 1 + r.nextInt(120)
                BigDecimal cost = BigDecimal.valueOf(1_000_000L + r.nextInt(9_000_000), scale)
                BigDecimal residualRate = BigDecimal.valueOf(r.nextInt(3001), 4)
                BigDecimal residual = cost.multiply(residualRate).setScale(scale, RoundingMode.HALF_UP)
                BigDecimal annualRate = BigDecimal.valueOf(r.nextInt(2001), 4)
                BigDecimal taxRate = BigDecimal.valueOf(r.nextInt(2001), 4)

                LeaseCalculator.Result result = LeaseCalculator.calculate(new LeaseCalculator.Input()
                        .acquisitionCost(cost).residualValue(residual).termMonths(term)
                        .advance(r.nextBoolean()).annualCalcRate(annualRate).taxRate(taxRate)
                        .currencyRounding(scale, RoundingMode.HALF_UP))
                assertLeaseInvariants(result, cost, residual, term)
            }

            runProperty('TAX_ALLOCATION_ROUNDING', 3333, random, counts, failures) { int n, Random r ->
                int scale = r.nextBoolean() ? 2 : 0
                int count = 1 + r.nextInt(120)
                List<BigDecimal> amounts = (1..count).collect {
                    BigDecimal.valueOf(1L + r.nextInt(10_000_000), scale)
                }
                BigDecimal rate = BigDecimal.valueOf(r.nextInt(2001), 4)
                boolean lumpSum = r.nextBoolean()
                List<BigDecimal> taxes = LeaseTaxHelper.allocate(amounts, rate, lumpSum, scale, RoundingMode.HALF_UP)

                assert taxes.size() == count
                assert taxes.every { it != null && it.signum() >= 0 }
                BigDecimal totalLease = amounts.inject(BigDecimal.ZERO) { a, b -> a.add(b) }
                if (lumpSum) {
                    BigDecimal totalTax = taxes.inject(BigDecimal.ZERO) { a, b -> a.add(b) }
                    BigDecimal expectedTotal = totalLease.multiply(rate).setScale(scale, RoundingMode.HALF_UP)
                    assert totalTax.compareTo(expectedTotal) == 0
                } else {
                    (0..<count).each { int i ->
                        BigDecimal expected = amounts[i].multiply(rate).setScale(scale, RoundingMode.HALF_UP)
                        assert taxes[i].compareTo(expected) == 0
                    }
                }
            }
        } finally {
            writeReport(counts, failures)
        }
        assert failures.isEmpty(), failures.take(5).toString()
        assert counts.values().sum(0) { int[] c -> c[0] } == TOTAL_CASES
    }

    /** Exact level-payment factor for a monthly interest rate, rounded up to scale 6. */
    private static BigDecimal annuityFactor(BigDecimal cost, BigDecimal residual, BigDecimal annualRate,
            int term, boolean advance) {
        double j = annualRate.doubleValue() / 12.0d
        double v = 1.0d / (1.0d + j)
        double annuity
        if (j == 0.0d) {
            annuity = term
        } else {
            annuity = (1.0d - Math.pow(v, term)) / j
            if (advance) {
                annuity *= (1.0d + j)
            }
        }
        double payment = (cost.doubleValue() - residual.doubleValue() * Math.pow(v, term)) / annuity
        return BigDecimal.valueOf(payment).divide(cost, 10, RoundingMode.HALF_UP)
                .setScale(6, RoundingMode.UP)
    }

    private static void assertLeaseInvariants(LeaseCalculator.Result result, BigDecimal cost,
            BigDecimal residual, int term) {
        List<LeaseCalculator.Row> rows = result.getRows()
        assert rows.size() == term
        BigDecimal principal = rows.inject(BigDecimal.ZERO) { a, row -> a.add(row.principalPortion) }
        BigDecimal interest = rows.inject(BigDecimal.ZERO) { a, row -> a.add(row.interestPortion) }
        BigDecimal lease = rows.inject(BigDecimal.ZERO) { a, row -> a.add(row.leaseAmount) }
        BigDecimal tax = rows.inject(BigDecimal.ZERO) { a, row -> a.add(row.taxAmount) }
        assert principal.compareTo(cost.subtract(residual)) == 0
        assert rows[-1].remainingPrincipal.compareTo(residual) == 0
        assert lease.compareTo(result.totalLeaseAmount) == 0
        assert interest.compareTo(result.totalInterestAmount) == 0
        assert tax.compareTo(result.totalTaxAmount) == 0
        LeaseCalculator.Row negative = rows.find { it.principalPortion.signum() < 0 || it.interestPortion.signum() < 0 }
        assert negative == null, "negative row: installment=${negative?.installmentNumber} " +
                "principal=${negative?.principalPortion} interest=${negative?.interestPortion} " +
                "remaining=${negative?.remainingPrincipal} cost=${cost} residual=${residual} term=${term}"
    }

    private static void runProperty(String id, int cases, Random random, Map<String, int[]> counts,
            List<Map<String, Object>> failures, Closure body) {
        int passed = 0
        for (int i = 0; i < cases; i++) {
            try {
                body.call(i, random)
                passed++
            } catch (Throwable t) {
                failures.add([property: id, caseNumber: i + 1,
                              message: (t.message ?: t.class.name).take(500)])
            }
        }
        counts[id] = [cases, passed] as int[]
    }

    private static void writeReport(Map<String, int[]> counts, List<Map<String, Object>> failures) {
        int total = counts.values().sum(0) { int[] c -> c[0] }
        int passed = counts.values().sum(0) { int[] c -> c[1] }
        Map<String, Object> report = [
                schemaVersion: '1.0',
                generatedAt  : Instant.now().toString(),
                seed         : SEED,
                totalCases   : total,
                passedCases  : passed,
                failedCases  : total - passed,
                properties   : counts.collect { String id, int[] c ->
                    [id: id, total: c[0], passed: c[1], failed: c[0] - c[1]]
                },
                failures     : failures
        ]
        File home = new File(System.getProperty('ofbiz.home', System.getProperty('user.dir')))
        File output = new File(home, 'runtime/qms/property-tests.json')
        output.parentFile.mkdirs()
        output.setText(JsonOutput.prettyPrint(JsonOutput.toJson(report)), 'UTF-8')
    }
}
