-- Licensed to the Apache Software Foundation (ASF) under one
-- or more contributor license agreements.  See the NOTICE file
-- distributed with this work for additional information
-- regarding copyright ownership.  The ASF licenses this file
-- to you under the Apache License, Version 2.0 (the
-- "License"); you may not use this file except in compliance
-- with the License.  You may obtain a copy of the License at
--
-- http://www.apache.org/licenses/LICENSE-2.0
--
-- Unless required by applicable law or agreed to in writing,
-- software distributed under the License is distributed on an
-- "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
-- KIND, either express or implied.  See the License for the
-- specific language governing permissions and limitations
-- under the License.

-- Migration for existing PostgreSQL databases (2026-11-11).
-- Fresh databases are created from entitydef/entitymodel.xml and do not
-- need this script. Run it once with OFBiz stopped.

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_tables
         WHERE schemaname = 'public' AND tablename = 'financial_product_lease_asset_type'
    ) AND NOT EXISTS (
        SELECT 1 FROM pg_tables
         WHERE schemaname = 'public' AND tablename = 'fin_prod_lease_asset_type'
    ) THEN
        ALTER TABLE financial_product_lease_asset_type RENAME TO fin_prod_lease_asset_type;
    END IF;

    IF EXISTS (
        SELECT 1 FROM pg_tables
         WHERE schemaname = 'public' AND tablename = 'lease_agreement_payment_schedule'
    ) AND NOT EXISTS (
        SELECT 1 FROM pg_tables
         WHERE schemaname = 'public' AND tablename = 'lease_agr_payment_schedule'
    ) THEN
        ALTER TABLE lease_agreement_payment_schedule RENAME TO lease_agr_payment_schedule;
    END IF;

    IF EXISTS (
        SELECT 1 FROM pg_tables
         WHERE schemaname = 'public' AND tablename = 'lease_component_revenue_account'
    ) AND NOT EXISTS (
        SELECT 1 FROM pg_tables
         WHERE schemaname = 'public' AND tablename = 'lease_comp_revenue_acct'
    ) THEN
        ALTER TABLE lease_component_revenue_account RENAME TO lease_comp_revenue_acct;
    END IF;

    -- STEP L19d (2026-12-05): LeaseVehicleReturnSettlement.
    IF EXISTS (
        SELECT 1 FROM pg_tables
         WHERE schemaname = 'public' AND tablename = 'lease_vehicle_return_settlement'
    ) AND NOT EXISTS (
        SELECT 1 FROM pg_tables
         WHERE schemaname = 'public' AND tablename = 'lease_vehicle_return_setl'
    ) THEN
        ALTER TABLE lease_vehicle_return_settlement RENAME TO lease_vehicle_return_setl;
    END IF;
END $$;
