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

package org.apache.ofbiz.finance.lease;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilProperties;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.entity.util.EntityUtilProperties;
import org.apache.ofbiz.finance.common.FinanceContractHelper;
import org.apache.ofbiz.finance.common.FinanceWorkEffortHelper;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.GenericServiceException;
import org.apache.ofbiz.service.LocalDispatcher;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * STEP L19a: vehicles of an auto lease ({@code SPEC_LEASE.md} 21).
 *
 * <ul>
 * <li>Identification on the lessor's core {@code FixedAsset}: VIN (車台番号) as {@code FixedAssetIdent}
 *     and the registration / inspection certificate (車検証) as one {@code FixedAssetRegistration} row
 *     per certificate (registrationNumber = 登録番号, fromDate = 交付日, thruDate = 有効期間の満了日).
 *     A new row is added at every inspection, so the history stays.</li>
 * <li>Asset type profile ({@code LeaseAssetTypeProfile} / {@code LeaseAssetTypeIdentReq}, nearest type up
 *     the FixedAssetType tree): the required identifiers and certificate are checked at the acceptance.</li>
 * <li>Inspection tasks ({@code FINWE_INSPECTION}): created by the batch the configured number of days before
 *     the expiry, one per contract x asset x expiry date, only when the expiry is within the lease (including
 *     re-lease). Recording the inspection adds the new certificate and completes the task.</li>
 * <li>Odometer readings: core {@code FixedAssetMeter} (DISTANCE, km), never decreasing.</li>
 * </ul>
 * Statutory periodic inspections (法定点検) use the maintenance plans of STEP L11 (LEASE_STAT_INSP).
 */
public final class LeaseVehicleServices {

    private static final String MODULE = LeaseVehicleServices.class.getName();
    private static final String RESOURCE = "FinanceUiLabels";

    public static final String IDENT_VIN = "VIN";
    public static final String METER_DISTANCE = "DISTANCE";
    public static final String TYPE_INSPECTION = "FINWE_INSPECTION";

    private LeaseVehicleServices() {
    }

    private static Map<String, Object> error(String key, Map<String, ? extends Object> args, Locale locale) {
        return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, key, args, locale));
    }

    private static Timestamp dayStart(Timestamp ts) {
        return UtilDateTime.getDayStart(ts);
    }

    private static GenericValue findAgreement(Delegator delegator, String leaseAgreementId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("LeaseAgreement").where("leaseAgreementId", leaseAgreementId)
                .cache(false).queryOne();
    }

    private static GenericValue lockAgreement(Delegator delegator, String leaseAgreementId) throws GenericEntityException {
        GenericValue agreement = findAgreement(delegator, leaseAgreementId);
        if (agreement == null) {
            return null;
        }
        FinanceContractHelper.lock(delegator, agreement.getString("financeContractId"));
        return findAgreement(delegator, leaseAgreementId);
    }

    private static GenericValue findAsset(Delegator delegator, String leaseAgreementId, String assetSeqId)
            throws GenericEntityException {
        return EntityQuery.use(delegator).from("LeaseAgreementAsset")
                .where("leaseAgreementId", leaseAgreementId, "assetSeqId", assetSeqId).queryOne();
    }

    // ------------------------------------------------------------------
    // Profile
    // ------------------------------------------------------------------

    /** Profile of the nearest asset type (walking up the parents) that has one; null = none. */
    public static GenericValue profile(Delegator delegator, String fixedAssetTypeId) throws GenericEntityException {
        String typeId = fixedAssetTypeId;
        int guard = 0;
        while (UtilValidate.isNotEmpty(typeId) && guard++ < 20) {
            GenericValue profile = EntityQuery.use(delegator).from("LeaseAssetTypeProfile")
                    .where("fixedAssetTypeId", typeId).cache().queryOne();
            if (profile != null) {
                return profile;
            }
            GenericValue type = EntityQuery.use(delegator).from("FixedAssetType")
                    .where("fixedAssetTypeId", typeId).cache().queryOne();
            typeId = type == null ? null : type.getString("parentTypeId");
        }
        return null;
    }

    /** Latest registration / inspection certificate of a fixed asset (newest fromDate), or null. */
    public static GenericValue latestRegistration(Delegator delegator, String fixedAssetId) throws GenericEntityException {
        if (UtilValidate.isEmpty(fixedAssetId)) {
            return null;
        }
        return EntityQuery.use(delegator).from("FixedAssetRegistration").where("fixedAssetId", fixedAssetId)
                .orderBy("-fromDate").cache(false).queryFirst();
    }

    /** Latest odometer reading (km) of a fixed asset, or null. */
    public static GenericValue latestMeter(Delegator delegator, String fixedAssetId) throws GenericEntityException {
        if (UtilValidate.isEmpty(fixedAssetId)) {
            return null;
        }
        return EntityQuery.use(delegator).from("FixedAssetMeter")
                .where("fixedAssetId", fixedAssetId, "productMeterTypeId", METER_DISTANCE)
                .orderBy("-readingDate").cache(false).queryFirst();
    }

    /**
     * Missing identification of an agreement asset at {@code onDate} (acceptance): the label arguments
     * {@code [labelKey, detail]}, or null when complete / no profile / no fixed asset (opening investment).
     */
    public static String[] missingIdentification(Delegator delegator, GenericValue asset, Timestamp onDate)
            throws GenericEntityException {
        GenericValue profile = profile(delegator, asset.getString("fixedAssetTypeId"));
        String fixedAssetId = asset.getString("fixedAssetId");
        if (profile == null || UtilValidate.isEmpty(fixedAssetId)) {
            return null;
        }
        for (GenericValue req : EntityQuery.use(delegator).from("LeaseAssetTypeIdentReq")
                .where("fixedAssetTypeId", profile.getString("fixedAssetTypeId")).cache().queryList()) {
            GenericValue ident = EntityQuery.use(delegator).from("FixedAssetIdent").where("fixedAssetId", fixedAssetId,
                    "fixedAssetIdentTypeId", req.getString("fixedAssetIdentTypeId")).cache(false).queryOne();
            if (ident == null || UtilValidate.isEmpty(ident.getString("idValue"))) {
                return new String[] {"FinanceLeaseVehicleIdentMissing", req.getString("fixedAssetIdentTypeId")};
            }
        }
        if ("Y".equals(profile.getString("requiresRegistration"))) {
            GenericValue reg = latestRegistration(delegator, fixedAssetId);
            Timestamp day = dayStart(onDate);
            if (reg == null || reg.getTimestamp("thruDate") == null || reg.getTimestamp("thruDate").before(day)
                    || reg.getTimestamp("fromDate").after(UtilDateTime.getDayEnd(onDate))) {
                return new String[] {"FinanceLeaseVehicleRegistrationMissing", ""};
            }
        }
        return null;
    }

    private static int inspectionDays(Delegator delegator, GenericValue profile) {
        if (profile != null && profile.getLong("inspectionTaskDays") != null) {
            return profile.getLong("inspectionTaskDays").intValue();
        }
        return Integer.parseInt(EntityUtilProperties.getPropertyValue("finance", "lease.vehicle.inspection.days", "60",
                delegator).trim());
    }

    private static String triggerKey(String assetSeqId, Timestamp expiry) {
        return assetSeqId + "/" + expiry.toString().substring(0, 10);
    }

    // ------------------------------------------------------------------
    // Services
    // ------------------------------------------------------------------

    /**
     * Register the VIN and / or a registration (inspection) certificate of an agreement asset
     * (agreement CONTRACTED, ACTIVE or TERMINATED; the asset must have its core FixedAsset).
     */
    public static Map<String, Object> recordLeaseVehicleRegistration(DispatchContext dctx, Map<String, Object> context) {
        Delegator delegator = dctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String leaseAgreementId = (String) context.get("leaseAgreementId");
        String assetSeqId = (String) context.get("assetSeqId");
        try {
            GenericValue agreement = lockAgreement(delegator, leaseAgreementId);
            if (agreement == null) {
                return error("FinanceRecordNotFound", UtilMisc.toMap("entityName", "LeaseAgreement", "id", leaseAgreementId), locale);
            }
            String status = agreement.getString("statusId");
            if (!"LEASEAGR_CONTRACTED".equals(status) && !"LEASEAGR_ACTIVE".equals(status)
                    && !LeaseTerminationServices.STATUS_TERMINATED.equals(status)) {
                return error("FinanceLeaseVehicleAgreementClosed", UtilMisc.toMap("leaseAgreementId", leaseAgreementId), locale);
            }
            GenericValue asset = findAsset(delegator, leaseAgreementId, assetSeqId);
            if (asset == null || UtilValidate.isEmpty(asset.getString("fixedAssetId"))) {
                return error("FinanceLeaseVehicleNoFixedAsset", UtilMisc.toMap("assetSeqId", assetSeqId), locale);
            }
            String fixedAssetId = asset.getString("fixedAssetId");
            String vin = (String) context.get("vin");
            if (UtilValidate.isNotEmpty(vin)) {
                GenericValue ident = delegator.makeValue("FixedAssetIdent", UtilMisc.toMap("fixedAssetId", fixedAssetId,
                        "fixedAssetIdentTypeId", IDENT_VIN, "idValue", vin.trim()));
                delegator.createOrStore(ident);
            }
            Map<String, Object> reg = storeRegistration(delegator, fixedAssetId, context, locale);
            if (reg != null) {
                return reg;
            }
            Map<String, Object> result = ServiceUtil.returnSuccess();
            result.put("fixedAssetId", fixedAssetId);
            return result;
        } catch (GenericEntityException e) {
            Debug.logError(e, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /**
     * Store the certificate given in the context (inspectionFromDate / inspectionThruDate / registrationNumber /
     * govAgencyPartyId / registrationDate). Returns an error map, or null (also when no certificate is given).
     * The registration number defaults to the one of the latest certificate.
     */
    private static Map<String, Object> storeRegistration(Delegator delegator, String fixedAssetId, Map<String, Object> context,
            Locale locale) throws GenericEntityException {
        Timestamp from = (Timestamp) context.get("inspectionFromDate");
        Timestamp thru = (Timestamp) context.get("inspectionThruDate");
        String number = (String) context.get("registrationNumber");
        if (from == null && thru == null && UtilValidate.isEmpty(number)) {
            return null;
        }
        if (from == null || thru == null || !dayStart(thru).after(dayStart(from))) {
            return error("FinanceLeaseVehicleCertificateInvalid", UtilMisc.toMap(), locale);
        }
        GenericValue latest = latestRegistration(delegator, fixedAssetId);
        if (latest != null && dayStart(from).before(dayStart(latest.getTimestamp("fromDate")))) {
            return error("FinanceLeaseVehicleCertificateOlder", UtilMisc.toMap("fromDate", latest.getTimestamp("fromDate")), locale);
        }
        if (UtilValidate.isEmpty(number) && latest != null) {
            number = latest.getString("registrationNumber");
        }
        GenericValue reg = delegator.makeValue("FixedAssetRegistration");
        reg.set("fixedAssetId", fixedAssetId);
        reg.set("fromDate", dayStart(from));
        reg.set("thruDate", dayStart(thru));
        reg.set("registrationNumber", number);
        reg.set("registrationDate", context.get("registrationDate") != null ? context.get("registrationDate")
                : latest != null ? latest.get("registrationDate") : dayStart(from));
        reg.set("govAgencyPartyId", UtilValidate.isNotEmpty((String) context.get("govAgencyPartyId"))
                ? context.get("govAgencyPartyId") : latest != null ? latest.get("govAgencyPartyId") : null);
        delegator.createOrStore(reg);
        return null;
    }

    /** Record an odometer reading (km) of an agreement asset; a reading may not be lower than an earlier one. */
    public static Map<String, Object> recordLeaseAssetMeter(DispatchContext dctx, Map<String, Object> context) {
        Delegator delegator = dctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String leaseAgreementId = (String) context.get("leaseAgreementId");
        String assetSeqId = (String) context.get("assetSeqId");
        try {
            GenericValue agreement = lockAgreement(delegator, leaseAgreementId);
            if (agreement == null) {
                return error("FinanceRecordNotFound", UtilMisc.toMap("entityName", "LeaseAgreement", "id", leaseAgreementId), locale);
            }
            GenericValue asset = findAsset(delegator, leaseAgreementId, assetSeqId);
            if (asset == null || UtilValidate.isEmpty(asset.getString("fixedAssetId"))) {
                return error("FinanceLeaseVehicleNoFixedAsset", UtilMisc.toMap("assetSeqId", assetSeqId), locale);
            }
            Map<String, Object> err = storeMeter(delegator, asset.getString("fixedAssetId"),
                    (BigDecimal) context.get("meterValue"), (Timestamp) context.get("readingDate"), null, locale);
            if (err != null) {
                return err;
            }
            return ServiceUtil.returnSuccess();
        } catch (GenericEntityException e) {
            Debug.logError(e, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    private static Map<String, Object> storeMeter(Delegator delegator, String fixedAssetId, BigDecimal value,
            Timestamp readingDate, String workEffortId, Locale locale) throws GenericEntityException {
        if (value == null || value.signum() < 0) {
            return error("FinanceLeaseVehicleMeterInvalid", UtilMisc.toMap("meterValue", value), locale);
        }
        Timestamp date = readingDate != null ? readingDate : UtilDateTime.nowTimestamp();
        for (GenericValue m : EntityQuery.use(delegator).from("FixedAssetMeter")
                .where("fixedAssetId", fixedAssetId, "productMeterTypeId", METER_DISTANCE).cache(false).queryList()) {
            Timestamp d = m.getTimestamp("readingDate");
            BigDecimal v = m.getBigDecimal("meterValue");
            if (v == null) {
                continue;
            }
            if ((!d.after(date) && v.compareTo(value) > 0) || (d.after(date) && v.compareTo(value) < 0)) {
                return error("FinanceLeaseVehicleMeterDecreasing", UtilMisc.toMap("meterValue", value, "lastValue", v), locale);
            }
        }
        GenericValue meter = delegator.makeValue("FixedAssetMeter");
        meter.set("fixedAssetId", fixedAssetId);
        meter.set("productMeterTypeId", METER_DISTANCE);
        meter.set("readingDate", date);
        meter.set("meterValue", value);
        meter.set("workEffortId", workEffortId);
        delegator.createOrStore(meter);
        return null;
    }

    /**
     * Record a vehicle inspection (車検) of a leased asset of an ACTIVE agreement: the new certificate
     * (inspectionFromDate = inspection date, inspectionThruDate = new expiry), the odometer reading,
     * and the completion of the inspection task of the previous expiry.
     */
    public static Map<String, Object> recordLeaseVehicleInspection(DispatchContext dctx, Map<String, Object> context) {
        Delegator delegator = dctx.getDelegator();
        LocalDispatcher dispatcher = dctx.getDispatcher();
        GenericValue userLogin = (GenericValue) context.get("userLogin");
        Locale locale = (Locale) context.get("locale");
        String leaseAgreementId = (String) context.get("leaseAgreementId");
        String assetSeqId = (String) context.get("assetSeqId");
        try {
            GenericValue agreement = lockAgreement(delegator, leaseAgreementId);
            if (agreement == null) {
                return error("FinanceRecordNotFound", UtilMisc.toMap("entityName", "LeaseAgreement", "id", leaseAgreementId), locale);
            }
            if (!"LEASEAGR_ACTIVE".equals(agreement.getString("statusId"))) {
                return error("FinanceLeaseAccountingRequiresActive", UtilMisc.toMap("leaseAgreementId", leaseAgreementId), locale);
            }
            GenericValue asset = findAsset(delegator, leaseAgreementId, assetSeqId);
            if (asset == null || UtilValidate.isEmpty(asset.getString("fixedAssetId"))
                    || !LeaseAcquisitionServices.ASSET_LEASED.equals(asset.getString("assetStatusId"))) {
                return error("FinanceLeaseAssetNotLeased", UtilMisc.toMap("assetSeqId", assetSeqId), locale);
            }
            String fixedAssetId = asset.getString("fixedAssetId");
            GenericValue previous = latestRegistration(delegator, fixedAssetId);
            Timestamp inspectionDate = context.get("inspectionDate") != null
                    ? (Timestamp) context.get("inspectionDate") : UtilDateTime.nowTimestamp();
            Map<String, Object> input = UtilMisc.toMap("inspectionFromDate", inspectionDate,
                    "inspectionThruDate", context.get("inspectionThruDate"),
                    "registrationNumber", context.get("registrationNumber"),
                    "govAgencyPartyId", context.get("govAgencyPartyId"));
            if (context.get("inspectionThruDate") == null) {
                return error("FinanceLeaseVehicleCertificateInvalid", UtilMisc.toMap(), locale);
            }
            Map<String, Object> err = storeRegistration(delegator, fixedAssetId, input, locale);
            if (err != null) {
                return err;
            }
            // STEP L19c: charges paid at the inspection for the new certificate period (weight tax).
            List<String> declIds = LeasePublicChargeServices.declareInspectionCharges(dctx, agreement, asset,
                    UtilDateTime.getDayStart(inspectionDate), UtilDateTime.getDayStart((Timestamp) context.get("inspectionThruDate")),
                    (BigDecimal) context.get("weightTaxAmount"), !"N".equals(context.get("payWeightTax")),
                    UtilDateTime.getDayStart(inspectionDate), userLogin);
            String workEffortId = null;
            if (previous != null && previous.getTimestamp("thruDate") != null) {
                workEffortId = FinanceWorkEffortHelper.completeTask(delegator, dispatcher, agreement.getString("financeContractId"),
                        TYPE_INSPECTION, triggerKey(assetSeqId, previous.getTimestamp("thruDate")), inspectionDate, userLogin);
            }
            if (context.get("meterValue") != null) {
                err = storeMeter(delegator, fixedAssetId, (BigDecimal) context.get("meterValue"), inspectionDate,
                        workEffortId, locale);
                if (err != null) {
                    return err;
                }
            }
            Map<String, Object> result = ServiceUtil.returnSuccess();
            result.put("workEffortId", workEffortId);
            result.put("leasePublicChargeDeclIds", declIds);
            return result;
        } catch (GenericEntityException | GenericServiceException e) {
            Debug.logError(e, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /**
     * For the leased assets of ACTIVE agreements with a certificate expiring within the profile's days
     * (default {@code lease.vehicle.inspection.days}) of the processing date and not after the lease end
     * (including re-lease): create the inspection task (one per contract x asset x expiry date).
     */
    public static Map<String, Object> runLeaseVehicleInspectionBatch(DispatchContext dctx, Map<String, Object> context) {
        Delegator delegator = dctx.getDelegator();
        LocalDispatcher dispatcher = dctx.getDispatcher();
        GenericValue userLogin = (GenericValue) context.get("userLogin");
        Timestamp processingDate = context.get("processingDate") != null
                ? (Timestamp) context.get("processingDate") : UtilDateTime.nowTimestamp();
        String onlyAgreement = (String) context.get("leaseAgreementId");
        String assignee = (String) context.get("assigneePartyId");
        Long daysAhead = (Long) context.get("daysAhead");
        long created = 0;
        long processed = 0;
        try {
            List<GenericValue> agreements = new ArrayList<>();
            if (UtilValidate.isNotEmpty(onlyAgreement)) {
                GenericValue a = findAgreement(delegator, onlyAgreement);
                if (a != null) {
                    agreements.add(a);
                }
            } else {
                agreements = EntityQuery.use(delegator).from("LeaseAgreement").where("statusId", "LEASEAGR_ACTIVE")
                        .orderBy("leaseAgreementId").queryList();
            }
            for (GenericValue agreement : agreements) {
                if (!"LEASEAGR_ACTIVE".equals(agreement.getString("statusId"))) {
                    continue;
                }
                String leaseAgreementId = agreement.getString("leaseAgreementId");
                Timestamp leaseEnd = null;
                for (GenericValue asset : EntityQuery.use(delegator).from("LeaseAgreementAsset")
                        .where("leaseAgreementId", leaseAgreementId, "assetStatusId", LeaseAcquisitionServices.ASSET_LEASED)
                        .orderBy("assetSeqId").queryList()) {
                    GenericValue profile = profile(delegator, asset.getString("fixedAssetTypeId"));
                    if (profile == null || !"Y".equals(profile.getString("requiresRegistration"))) {
                        continue;
                    }
                    GenericValue reg = latestRegistration(delegator, asset.getString("fixedAssetId"));
                    Timestamp expiry = reg == null ? null : reg.getTimestamp("thruDate");
                    if (expiry == null) {
                        continue;
                    }
                    int days = daysAhead != null ? daysAhead.intValue() : inspectionDays(delegator, profile);
                    Timestamp horizon = UtilDateTime.getDayEnd(UtilDateTime.adjustTimestamp(processingDate, Calendar.DAY_OF_MONTH, days));
                    if (expiry.after(horizon)) {
                        continue;
                    }
                    if (leaseEnd == null) {
                        leaseEnd = LeaseReLeaseServices.effectiveEndDate(delegator, agreement);
                    }
                    if (leaseEnd != null && dayStart(expiry).after(dayStart(leaseEnd))) {
                        continue;                                               // expires after the lease: no inspection
                    }
                    String assetSeqId = asset.getString("assetSeqId");
                    FinanceWorkEffortHelper.Task task = FinanceWorkEffortHelper.ensureTask(delegator, dispatcher,
                            agreement.getString("financeContractId"), TYPE_INSPECTION, triggerKey(assetSeqId, expiry),
                            "Vehicle inspection " + leaseAgreementId + "/" + assetSeqId,
                            "Inspection (車検) of " + asset.getString("assetName") + " "
                                    + (reg.getString("registrationNumber") == null ? "" : reg.getString("registrationNumber"))
                                    + ", certificate expires " + expiry.toString().substring(0, 10),
                            UtilDateTime.adjustTimestamp(expiry, Calendar.DAY_OF_MONTH, -days), expiry, assignee,
                            asset.getString("fixedAssetId"), userLogin);
                    if (task.isCreated()) {
                        created++;
                    }
                }
                processed++;
            }
            Map<String, Object> result = ServiceUtil.returnSuccess();
            result.put("processedAgreementCount", processed);
            result.put("createdCount", created);
            return result;
        } catch (GenericEntityException | GenericServiceException e) {
            Debug.logError(e, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }
}
