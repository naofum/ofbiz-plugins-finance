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

-- The entity field remains sourceLeaseAdvanceReceiptId (so services and
-- forms do not change); only the column name is shortened to fit OFBiz's
-- 30-character limit.
DO $$
BEGIN
    IF EXISTS (
        SELECT 1
          FROM information_schema.columns
         WHERE table_schema = 'public'
           AND table_name = 'lease_advance_receipt'
           AND column_name = 'source_lease_advance_receipt_id'
    ) THEN
        ALTER TABLE lease_advance_receipt
            RENAME COLUMN source_lease_advance_receipt_id TO source_advance_receipt_id;
    END IF;
END $$;

-- Keep the physical index names in sync with the shortened model names.
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_indexes
         WHERE schemaname = 'public' AND indexname = 'finctrpty_party_idx'
    ) THEN
        EXECUTE 'ALTER INDEX public.finctrpty_party_idx RENAME TO finctrpty_pty_idx';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_indexes
         WHERE schemaname = 'public' AND indexname = 'finctrwe_trigger_uq'
    ) THEN
        EXECUTE 'ALTER INDEX public.finctrwe_trigger_uq RENAME TO finctrwe_trig_uq';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_indexes
         WHERE schemaname = 'public' AND indexname = 'loandelact_finctr_idx'
    ) THEN
        EXECUTE 'ALTER INDEX public.loandelact_finctr_idx RENAME TO loandelact_ctr_idx';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_indexes
         WHERE schemaname = 'public' AND indexname = 'leasepcd_legacy_idx'
    ) THEN
        EXECUTE 'ALTER INDEX public.leasepcd_legacy_idx RENAME TO leasepcd_lgcy_idx';
    END IF;
END $$;
