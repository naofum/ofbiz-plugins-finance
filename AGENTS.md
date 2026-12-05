# AGENTS.md

## Project Context
- Apache OFBiz Webアプリケーション
- The Data Model Resource BookのFinance Servicesモデルに準拠する
- 開発対象のfinance機能は `plugins/finance/` にある。
- 要件定義は `REQUIREMENTS.md`（ローン）と `REQUIREMENTS_LEASE.md`（共通層・リース、STEP L0〜）、詳細仕様・運用記録は `SPEC_COMMON.md`（共通層）・`SPEC.md`（ローン層）・`SPEC_LEASE.md`（リース層）を正とする。
- 審査（与信審査）の拡張は `REQUIREMENTS_UNDERWRITING.md`・`SPEC_UNDERWRITING.md`（STEP U0〜U9、共通層 `org.apache.ofbiz.finance.common.underwriting`）。既存の `LoanUnderwriting` と状態遷移はそのまま使い、審査の設定がない商品は手入力の審査で動く。最終の判断は人が行い、AI の出力を判断の根拠・否決の理由にしない。
- Web 申込・顧客ポータルは別プラグイン `efinance` として作る予定で、要件・設計は `REQUIREMENTS_EFINANCE.md`・`SPEC_EFINANCE.md`（STEP W0〜W9）。efinance は finance の公開サービスを呼び（業務の状態は finance の状態遷移サービスだけが変える）、ecommerce には依存しない。finance は efinance を参照しない。
- ALM（資産負債管理）は別プラグイン `alm` として作る予定で、要件・設計は `REQUIREMENTS_ALM.md`・`SPEC_ALM.md`（alm を作るまで本プラグインに置く）。alm は finance の共通層だけを使い、finance は alm を参照しない。
- リース借手（一般の事業会社）向けは別プラグイン `lessee` として作る予定で、要件・設計は `REQUIREMENTS_LESSEE.md`・`SPEC_LESSEE.md`（lessee を作るまで本プラグインに置く）。lessee は finance に依存しない。転貸リースは lessee と finance の両方に依存する任意の橋渡しプラグイン `leasesublease` で扱う（`plugins/leasesublease/REQUIREMENTS_LEASESUBLEASE.md`・`SPEC_LEASESUBLEASE.md`）。finance の「貸手側のみ」の範囲は変えない。
- Windows環境では `gradlew.bat` を使用する。
- リース業務は同一プラグイン内に追加する。プラグイン内は共通層・ローン層・リース層に分け、依存は「ローン層→共通層」「リース層→共通層」のみとする。ローン層とリース層は互いを参照しない（詳細は `REQUIREMENTS_LEASE.md` 1.2）。
- 層とパッケージ：共通層 `org.apache.ofbiz.finance.common`、ローン層 `org.apache.ofbiz.finance.loan`、リース層 `org.apache.ofbiz.finance.lease`。共通層のJavaはローン層・リース層のクラスをimportしない（契約種別ごとの処理は `FinanceContractAdapter` 経由。実装クラスは `finance.properties` の `contract.adapter.<contractTypeId>` で登録する）。

## Common Layer Rules（共通層）
- ローン契約・リース契約は、作成時に必ず共通契約台帳 `FinanceContract` を1件作成し、各層の契約から `financeContractId` で1:1に参照する（`FinanceContractHelper.createContract`）。
- `FinanceContract.statusId`（`FINCTR_*`）は各層の契約状態の写しである。各層の状態遷移サービスの中でだけ `FinanceContractHelper.updateStatus` により更新し、CRUDで直接変更しない。
- 同一契約の計上・請求・入金・延滞処理は、`FinanceContract.processingLockVersion` の条件付き更新（`FinanceContractHelper.lock`）で直列化する。`LoanAgreement.processingLockVersion` は廃止済みで使用しない。
- 与信判定は、同一顧客の `FINCTR_CONTRACTED` / `FINCTR_ACTIVE` の `FinanceContract`（ローン・リース合算）の元本で行う（`FinanceContractHelper.sumExposurePrincipal`、与信枠チェックは共通の `financeValidateCustomerCreditLimit`）。
- 延滞判定・遅延損害金・督促・償却は共通層の `FinanceDelinquencyServices` が `FinanceContract` を起点に処理する。延滞関連レコードには `financeContractId` を必ず設定する（`loanAgreementId` は互換用）。契約種別ごとの延滞額（元本・利息・消費税）、遅延損害金の計算基礎、償却の貸方科目は `FinanceContractAdapter` が返す（リースは `LeaseContractAdapter`、計算基礎は `lease.latefee.base`）。
- 審査は `LOANUW_IN_REVIEW` で作成し、承認・否決後は変更不可。承認・否決は状態、decision、reviewDateを一貫して確定する。審査には `applicationTypeId`（LOAN/LEASE）と `applicationId` を設定する。
- entity-auto等の通常CRUDで業務STATUSを変更してはならない。対応する状態遷移サービスを使用する（全層共通）。
- 誤操作の取消（STEP L15a、`SPEC_COMMON.md` 11 章）は操作ごとの専用サービス（`reverseLease*` / `reverseLoan*`）だけで行う。FINANCE_ADMIN（`financeAdminPermission`）と理由が必須で、後続の処理（請求・入金・計上・延滞・後続の変更）がある場合は取り消さない。元の記録は消さず、逆仕訳（`FinanceGlHelper.reverseTransaction`）と `FinanceReversal` を足す。取消用の状態遷移は汎用の状態サービスでは使えないようにする。
- 人が行う作業（満了時の返還・引取り、督促活動、保守作業 等）は core の `WorkEffort` でタスク化し、共通層の `FinanceContractWorkEffort` で契約に紐付ける（STEP L7〜、`plugins/finance/REQUIREMENTS_LEASE.md` 3.5）。WorkEffort の状態は作業の完了だけを表し、業務STATUSを変えない（業務サービスの結果としてタスクを完了にする）。タスクの自動作成は契約×作業種別×きっかけごとに1件（冪等）。バッチの定期実行は WorkEffort ではなくジョブスケジューラで行う。
- 契約の取引先（役割・持分・期間）は共通層の `FinanceContractParty`、基本契約と個別契約の関係は `FinanceContract.parentFinanceContractId` で表す（STEP L10a、`plugins/finance/SPEC_COMMON.md` 10 章）。契約作成時は `FinanceContractHelper.createContract` の貸手組織つきの版を使い、顧客と貸手組織を 100% で登録する。役割は `FIN_CTR_ROLE` 配下の `RoleType` だけを使い、契約種別ごとの役割は `FinanceContractAdapter` が返す。既存の業務処理（請求・与信・延滞・税）は各層の取引先列を読み続け、土台を読むように切り替えるときは、その STEP の仕様書に記録する。
- 期日の営業日調整（STEP L15b、`SPEC_COMMON.md` 12 章）は、商品のカレンダー（`FinancialProductCalendar` → `finance.properties` の `business.calendar.ids` → 土日のみ）を `FinanceBusinessCalendar` で読み、`BusinessDayCalculator.adjust(…, calendar)` に渡す。カレンダーは core `TechDataCalendar`（曜日の定義と例外日）で、どれか 1 つでも休みなら休業日。新しく表を作る処理（見積・検収・条件変更・繰上返済）を追加するときは、カレンダーを渡す形を使う。既存の確定表の期日は計算し直さない。利息・リースの期間は暦日のまま。
- 開始時投資額モード（STEP L22-C、`SPEC_LEASE.md`）は、物件を購入せず既存のリース投資資産を引き継ぐ汎用の追加拡張。`LEASE_REV_OPENING` の `OpeningInvestment` だけ `requiresPurchase()` が false を返し、`acceptLeaseAgreement` は購入記録を要求しない。既存の第1法・オペレーティングの分岐は変えない。sublease 専用の依存や lessee への参照は入れない。

## Loan Layer Rules（ローン層）
- LoanApplicationは作成時に必ず `LOANAPP_RECEIVED`。内容更新はRECEIVED中だけに限定し、状態変更は専用ステータス遷移サービスのみを使用する。
- LoanQuoteは生成後に不変。条件変更は更新せず新規見積を作成する。請求は見積案でなく `LoanAgreementRepaymentSchedule`（契約確定返済表）だけを参照する。
- 契約作成には、承認済み申込、受理済み見積、承認済み審査、完全な返済表が必要。契約作成時に返済表をスナップショットし、同一見積からの契約は1件だけとする。

## Loan Accounting Rules（ローン層）
- STEP 3は既存の `Invoice`、`Payment`、`PaymentApplication`、`AcctgTrans` を再利用する。
- 月次利息は設定された日割り基準（既定Actual/365）の日次残元本方式で計算する。月中再実行は直前計上期間の翌日から増分計上する。
- 月次バッチは期日順に「期日まで利息計上 → 請求・未収利息振替 → 処理日まで残期間の増分計上」を行い、利息収益を二重計上しない。
- 請求はInvoiceをREADY化し、元本債権・未収利息・利息収益・売掛金のGL整合を保つ。入金・消込のcore GL仕訳も転記する。
- 残元本は、有効なPaymentApplicationと `PMNT_RECEIVED` / `PMNT_CONFIRMED` のPaymentを正本として利息優先で算定する。請求しただけでは元本を減額しない。

## Lease Layer Rules（リース層）
- 詳細は `REQUIREMENTS_LEASE.md` を正とする。リース申込は `LeaseApplication`（作成時 `LEASEAPP_RECEIVED`）、見積は生成後不変、請求は契約確定リース料表のみを参照する。
- リース商品は `LEASE` 配下の `FinancialProductType` と `FinancialProductLease`（1:1）で定義する。リース区分は商品種別から導出し、不一致を許さない。
- リース申込の内容・希望物件（`LeaseApplicationAsset`）の変更は `LEASEAPP_RECEIVED` 中だけ。希望物件のない申込は、申込・審査とも承認できない。
- リースの審査は共通審査（`createLeaseUnderwriting` → `createFinanceUnderwriting`、`applicationTypeId=LEASE`）を使い、承認時の検証は `finance.properties` の `underwriting.approval.validator.LEASE` に登録する。
- リース見積は生成後不変（取得価額＝希望物件の見積額合計）。リース契約は `LEASEAGR_CONTRACTED` で作成し、`ACTIVE` への遷移は検収（`acceptLeaseAgreement`）でのみ行う。検収日がリース開始日で、確定リース料表を新しい revision に作り直し、開始仕訳を契約ごとに 1 回だけ計上する。物件購入後の契約取消は不可。
- 収益計上はファイナンスリース第1法（リース取引開始日に売上高・売上原価を計上し、利息相当額を繰延リース利益として利息法で戻し入れる）を主とする。
- リースの請求・繰延リース利益の戻入・入金は検収済み（`LEASEAGR_ACTIVE`）の契約だけで行い、請求は現在の revision の確定リース料表の回ごとに 1 件（冪等）とする。請求時に売上は計上しない（借 売掛金 ／ 貸 リース投資資産・リース債権・仮受消費税）。
- 繰延リース利益の戻入は「累計戻入額（計上日まで）− 計上済み累計」で増分計上し、二重計上しない。満了時の累計は開始時の繰延リース利益と一致させる。方式ごとの仕訳は `LeaseRevenueStrategy` に置く。
- リースの未回収元本は、有効な PaymentApplication と `PMNT_RECEIVED` / `PMNT_CONFIRMED` の Payment を正本とし、請求書ごとに消費税 → 利息相当額 → 元本回収額の順に充当して算定する。請求しただけでは減額しない。
- リースの消費税率は検収日（リース開始日）に有効な core `TaxAuthorityRateProduct`（商品の税カテゴリ）で契約に固定し、請求日の税率は使わない。計上時期（各回／開始時一括、`LEASE_TAX_TIMING`）も検収時に固定する。端数は通貨別端数処理で、開始時一括は総額を 1 回丸めて最終回で調整する。
- 貸手所有物件の公租公課（償却資産税・自動車税・重量税 等）は `LeasePublicCharge*` で扱う（STEP L10b、`SPEC_LEASE.md` 12 章）。税目ごとの規則（計算方法・課税団体・賦課期日・免税点・GL 科目）は `LeasePublicChargeType`、物件種別ごとの対象税目は `LeasePublicChargeAssetType`、計算方式は `LeasePublicChargeCalculator` に置く。申告は物件の所有持分（`LeaseAgreementAsset.ownershipShare`）で按分する。旧 `LeasePropertyTax*` は移行（`migrateLeasePropertyTaxData`）のためだけに残しており、業務ロジックで使わない。
- メンテナンスリース（STEP L11、`SPEC_LEASE.md` 13 章）：保守料は構成要素 `LSCMP_MAINTENANCE` で、必ず区分として請求時に保守料収益（`LEASE_MAINT_REVENUE`）へ計上する。構成要素の種類ごとの収益科目は `LeaseComponentRevenueAccount` に置く。保守の予定・実績は `LeaseMaintRecord`（業務STATUS `LSMNT_*`）が正で、core `FixedAssetMaint` とタスク（`FINWE_MAINTENANCE`）はそれに合わせて更新する。保守原価は保守業者の仕入請求書で計上する。
- オペレーティングリース（STEP L12、`SPEC_LEASE.md` 14 章）：収益計上方法は `LEASE_REV_OPERATING`（リース区分 `LEASE_CLS_OPERATING` と 1:1）。物件は賃貸資産として計上し、`LeaseDepreciationServices` がリース期間定額法（残存価額＝見積残価）で月次償却する（core の `calculateFixedAssetDepreciation` は使わない）。受取リース料は請求時に計上し、売上高・繰延リース利益は使わない。消費税は各回のみ。会計の違いは `LeaseRevenueStrategy` の実装（`defersProfit` / `depreciatesAsset`）で分岐させ、区分の文字列比較を増やさない。
- 再リース（STEP L13、`SPEC_LEASE.md` 15 章）：元の契約に `LeaseReLease`（業務STATUS `LSREL_*`）を追加し、契約は ACTIVE のまま。リースの終了日を使う判定（返還・完了・満了の返還タスク・保守予定）は `LeaseReLeaseServices.effectiveEndDate` を使う。再リース料は前受（224700）で請求し月次で受取再リース料へ按分、残存簿価は再リース期間で償却する。再リースの請求書は回収状況・入金・延滞の対象に含める。
- 中途解約（STEP L14、`SPEC_LEASE.md` 16 章）：`terminateLeaseAgreement` だけが `LEASEAGR_ACTIVE` → `LEASEAGR_TERMINATED` に変える（汎用の状態サービスでは不可）。解約後は請求・戻入・償却を止めるが、入金・延滞・引揚（返還）は続ける（判定は `LeaseTerminationServices.isCollectible`）。共通台帳は回収完了まで `FINCTR_ACTIVE`。規定損害金は未経過リース料の現在価値（不課税）で、損害金の請求書も回収状況・入金・延滞の対象に含める。
- 条件変更（STEP L15、`SPEC_LEASE.md` 17 章）：`createLeaseModification` が未請求の最初の回から確定リース料表を新しい revision で作り直す（請求済みの回は写す）。元本の回収額は変えず、ファイナンスは利息相当額の増減を投資資産と繰延リース利益で調整する。変更前後は `LeaseModification` に残す。開始時一括の消費税の契約は総額が変わる変更を不可。
- 前受リース料・保証金（STEP L15c、`SPEC_LEASE.md` 19 章）：受け取りは `receiveLeaseAdvance`（core `CUSTOMER_DEPOSIT`、`overrideGlAccountId` に負債科目）、記録は `LeaseAdvanceReceipt`（業務STATUS `LSADVST_*`）。前受リース料は新しい請求書を作ったときに `LeaseAdvanceServices.applyAdvances` で自動充当する（請求書を作る処理を追加するときはこれを呼ぶ）。充当順は受け取りごとの `applyOrderEnumId`（`LSADV_ORD_OLDEST` 古い回から・既定／`LSADV_ORD_LAST` 最終回から。最終回からは充当時点の現在の revision の表で割り当て、請求済みの回だけに充当し、再リース・損害金には精算でだけ充当する）。保証金は自動充当せず、`settleLeaseAdvances`（返還・解約の後、または取消の前）で未払へ充当し、残りを `CUSTOMER_REFUND` で返す。残高のある受け取りがあるうちは完了・取消をしない。充当額の正本は core の PaymentApplication。
- 物件分割・契約分割（STEP L15d、`SPEC_LEASE.md` 20 章）：物件分割は `splitLeaseAgreementAsset`（数量の比で取得価額・FixedAsset・償却記録を分け、仕訳なし）、契約分割は `splitLeaseAgreement` だけが `LEASEAGR_ACTIVE` → `LEASEAGR_SPLIT` に変える（汎用の状態サービスでは不可）。按分は取得価額の比で、端数は最後の契約で調整する。新しい契約は第 k 回（未請求の最初の回）からの表（revision 1、回の番号・期日は元のまま）・新しい共通台帳・`splitFromLeaseAgreementId`・`openingPrincipal` を持つ。表の最初の回が 1 とは限らないので、表の回を番号で直接引く処理（`get(k - 1)` 等）を書かず、残元本の起点は `LeaseSplitServices.startPrincipal` を使う。分割済の契約は請求済みの回だけを回収し（`isCollectible`）、未請求の回は延滞にしない（`wasSplit`）。前受金・保証金の残高は同じ比で新しい契約へ振り替える（`transferForSplit`）。
- 自動車リース（STEP L19、`SPEC_LEASE.md` 21 章）：車台番号は core `FixedAssetIdent`（`VIN`）、車検証は core `FixedAssetRegistration` の 1 行（`thruDate`＝車検満了日、車検ごとに行を足す）、走行距離は core `FixedAssetMeter`（`DISTANCE`）で持ち、finance に重複した列を作らない。物件種別ごとの必須項目は `LeaseAssetTypeProfile` / `LeaseAssetTypeIdentReq`（親の種別をたどる、`LeaseVehicleServices.profile`）で、検収時に確認する。車検タスクは `FINWE_INSPECTION`（契約×物件×満了日で 1 件）。
- 都度請求（STEP L19b、`SPEC_LEASE.md` 21.7）：リース料表以外の請求は `createLeaseCharge`（`LeaseCharge`、業務STATUS `LSCHG_*`）だけで作る。貸方の科目と消費税の既定は `LeaseChargeType`、税率は請求日のもの。都度請求の請求書は `LeaseChargeServices.chargeInvoices` で契約の請求書の一覧（入金・前受金・延滞・完了・将来キャッシュフロー）に含め、延滞では遅延損害金の計算基礎に入れない。返還した物件の `chargePendingFlag` が Y の間は完了しない。取消は入金・充当のない請求だけ（`cancelLeaseCharge`、理由必須）。
- 法定費用・保険（STEP L19c、`SPEC_LEASE.md` 21.8）：構成要素の消費税の既定は `LeaseComponentRevenueAccount.defaultTaxClassEnumId`（`LeaseComponentSettings.defaultTaxClass`）。重量税のように車検ごとに納める税目は `LeasePublicChargeType.assessmentEventEnumId=LSPC_EVT_INSPECT` で、毎年の申告に入れず、`recordLeaseVehicleInspection` で申告・納付する（`declareInspectionCharges`）。
- クローズドエンド／オープンエンド・超過走行（STEP L19d、`SPEC_LEASE.md` 21.9）：条件（`residualSettlementEnumId`・`mileageLimitPerMonth`・`excessMileageRate`）は商品の既定から見積で決め、契約へ写す。オープンエンドか上限のある契約は返還で自動的に精算待ちにし、`settleLeaseVehicleReturn`（物件ごとに 1 回、`LeaseVehicleReturnSettlement`）で超過走行と残価を都度請求・充当（`LEASE_OFFSET`）・返金し、精算待ちを外す。
- フリート契約（STEP L19e、`SPEC_LEASE.md` 21.10）：基本契約は `LeaseMasterAgreement`（業務STATUS `LSMA_*`）と共通台帳（契約種別 `LEASE_MASTER`、元本 0、アダプタなし）。個別契約は今の流れで作り、申込の `leaseMasterAgreementId` から契約の作成で共通台帳の親につなぐ。請求・入金・延滞は個別契約のままで、基本契約は照会（`getLeaseMasterAgreementSummary`）だけ。基本契約の条件は見積で商品の既定より優先する。
- 全損（STEP L19f、`SPEC_LEASE.md` 21.11）：全損は `terminateLeaseAgreement` の `terminationTypeEnumId=LSTT_TOTAL_LOSS` で、物件は解約日に返還・全損処分（`LEASE_DISP_TOTALLOSS`）する。保険金は `receiveLeaseInsuranceProceeds`（`LeaseInsuranceClaim`）で受け、未払に古い順に充当し、残りを借手へ返す。

## Data Rules
- `data/*TypeData.xml` はseed、`data/*DemoData.xml` はdemo、`testdef/data/*` はテスト専用。用途を混在させない。
- STATUSデモは完成済み業務スナップショットであり、本番サービスの状態遷移制約を緩和しない。
- `FinanceExchangeRateDemoData.xml` のUSD/JPY固定レートはdemo reader専用。`UomConversionDated` はOFBiz全体で共有されるため、本番環境へdemo readerを投入しない。
- デモ投入時は、為替レートが同一インスタンス全体へ影響することを確認する。

## Validation
- XML変更時は整形式を確認する。
- Java/Groovy変更時は次を実行する。

  ```powershell
  .\gradlew.bat compileJava compileGroovy
  .\gradlew.bat "ofbiz --test component=finance"
  ```

- テスト前に通常のOFBizが停止していることを確認する。テスト用OFBizはコマンドが起動・停止する。
- テスト結果は `runtime/logs/test-results/financetests.xml` で `errors="0"` と `failures="0"` を確認する。
- テストの日付は実行日に依存させない。期日・処理日は固定日、または実行日より十分に前の日付を使う（例：`LoanLifecycleTests` の月初バッチは 2026-06-15 と 2026-07-15 の固定日）。
- テスト実行を途中で中断すると、テスト用データが一部残り次回のテストが失敗することがある（例：`TEST_LOANAPP_AGR` の承認済み審査）。失敗時は残存データを確認する（詳細は `SPEC_COMMON.md` 運用メモ）。
- 新しいseedファイルを追加・登録した場合は、テスト前に `.\gradlew.bat "ofbiz --load-data readers=seed --load-data component=finance"` でseedを投入する（テスト用delegatorは既定DBを共有する）。
- demoデータを変更した場合は、必要に応じて次を実行して実ロードを確認する。

  ```powershell
  .\gradlew.bat "ofbiz --load-data readers=demo --load-data component=finance"
  ```

## Change Boundaries
- finance機能は原則として `plugins/finance/` に実装する。
- core変更が必要な場合は、理由、影響範囲、代替案、検証結果を、その変更を必要とした層の仕様書（共通層は `SPEC_COMMON.md`、ローン層は `SPEC.md`、リース層は `SPEC_LEASE.md`）に記録する。
- 現在、消込解除の整合性のため次のcore修正が含まれる。

  ```text
  applications/accounting/src/main/groovy/org/apache/ofbiz/accounting/payment/PaymentServices.groovy
  ```

  `removePaymentApplication()` の `statustId` 誤記を `statusId` へ修正し、PAID InvoiceをREADYへ戻してpaidDateをクリアし、遷移エラーを伝播する。financeプラグイン単体の配布には含まれないため、デプロイ時はcore差分も同時に扱う。
- 全角の文字（U+FF00〜FFEF、「（）」など）が core の入力チェックで拒否される誤判定のため、次の core 修正が含まれる（`SPEC_COMMON.md` 15 章）。これも配布時に core 差分として扱う。

  ```text
  framework/base/src/main/java/org/apache/ofbiz/base/util/UtilCodec.java
  framework/base/src/test/java/org/apache/ofbiz/base/util/UtilCodecTests.java
  ```

## Repository and Database Safety
- この作業ツリーではGitメタデータが利用できない場合がある。`git diff`を前提にせず、対象ファイル、実ロード、コンパイル、テスト結果で検証する。
- 旧テストDBテーブルや反復開発で残った列は、明示的な依頼なしに削除しない。
- 既知の旧テーブル・列に関する警告は、現行entity、データロード、financeテストへの影響を確認してから扱う。
