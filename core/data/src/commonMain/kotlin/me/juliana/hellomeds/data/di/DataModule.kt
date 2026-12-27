// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.di

import androidx.room.RoomDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.juliana.hellomeds.data.crypto.DatabaseKeyManager
import me.juliana.hellomeds.data.crypto.configureEncryptedDriver
import me.juliana.hellomeds.data.database.AppDatabase
import me.juliana.hellomeds.data.database.migrations.MIGRATION_3_4
import me.juliana.hellomeds.data.database.migrations.MIGRATION_4_5
import me.juliana.hellomeds.data.database.migrations.MIGRATION_5_6
import me.juliana.hellomeds.data.database.migrations.MIGRATION_6_7
import me.juliana.hellomeds.data.database.migrations.Migration7To8
import me.juliana.hellomeds.data.database.migrations.Migration8To9
import me.juliana.hellomeds.data.database.seedDefaultImportanceLabels
import me.juliana.hellomeds.data.repository.ImportanceLabelRepository
import me.juliana.hellomeds.data.repository.MedicationHistoryRepository
import me.juliana.hellomeds.data.repository.MedicationRepository
import me.juliana.hellomeds.data.repository.ScheduleRepository
import me.juliana.hellomeds.data.repository.StockTrackingRepository
import me.juliana.hellomeds.data.service.MedicationDataClearer
import me.juliana.hellomeds.data.service.CycleTransitionPlanner
import me.juliana.hellomeds.data.service.DoseRecorder
import me.juliana.hellomeds.data.service.ScheduleEditor
import me.juliana.hellomeds.data.service.StockAlerts
import me.juliana.hellomeds.data.service.StockReader
import me.juliana.hellomeds.data.service.ScheduleProjector
import me.juliana.hellomeds.data.preferences.ReliabilityPreferences
import me.juliana.hellomeds.data.service.StockPredictionEngine
import me.juliana.hellomeds.data.service.UnloggedDoseResolver
import me.juliana.hellomeds.data.util.MissedDoseDetector
import me.juliana.hellomeds.data.util.ReliabilityStateProvider
import me.juliana.hellomeds.data.database.DATABASE_SCHEMA_VERSION
import me.juliana.hellomeds.data.database.DatabaseDowngradeException
import me.juliana.hellomeds.data.database.DatabaseSchemaGuard
import me.juliana.hellomeds.data.database.isDowngrade
import me.juliana.hellomeds.data.util.RoomTransactionRunner
import me.juliana.hellomeds.data.util.SystemTimeProvider
import me.juliana.hellomeds.data.util.TimeProvider
import me.juliana.hellomeds.data.util.TransactionRunner
import org.koin.core.module.Module
import org.koin.dsl.bind
import org.koin.dsl.module

expect val platformDataModule: Module

val dataModule = module {
    includes(platformDataModule)

    // Single source of truth for "now", see TimeProvider.kt for rationale.
    single<TimeProvider> { SystemTimeProvider() }

    // Database (encrypted via SQLCipher).
    // Migrations are registered via .addMigrations(...). There is intentionally no
    // fallbackToDestructiveMigration(), so a missing migration throws at startup rather
    // than silently wiping user health data. A downgrade throws as well. The UI checks
    // DatabaseSchemaGuard first and offers to wipe on the user's request.
    single<AppDatabase> {
        val guard = get<DatabaseSchemaGuard>()
        if (guard.isDowngrade()) throw DatabaseDowngradeException()
        val builder = get<RoomDatabase.Builder<AppDatabase>>()
            .addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, Migration7To8(), Migration8To9())
        configureEncryptedDriver(builder, get<DatabaseKeyManager>())
            .build()
            .also { db ->
                CoroutineScope(Dispatchers.Default).launch {
                    seedDefaultImportanceLabels(db.importanceLabelDao())
                    guard.recordVersion(DATABASE_SCHEMA_VERSION)
                }
            }
    } bind RoomDatabase::class

    // Production wraps Room's writer connection. Tests can substitute a runner that
    // does not need the Room builder.
    single<TransactionRunner> { RoomTransactionRunner(get<AppDatabase>()) }

    // DAOs
    single { get<AppDatabase>().importanceLabelDao() }
    single { get<AppDatabase>().medicationDao() }
    single { get<AppDatabase>().scheduleDao() }
    single { get<AppDatabase>().medicationHistoryDao() }
    single { get<AppDatabase>().stockAdjustmentDao() }
    single { get<AppDatabase>().notificationSessionDao() }

    // Services
    single { ScheduleProjector(get(), get(), get(), get()) }
    single {
        UnloggedDoseResolver(
            projector = get(),
            scheduleDao = get(),
            medicationDao = get(),
            historyDao = get(),
            transactionRunner = get(),
            timeProvider = get(),
            state = get<ReliabilityPreferences>(),
            reconciler = get(),
        )
    }
    single {
        MedicationDataClearer(
            medicationDao = get(),
            scheduleDao = get(),
            historyDao = get(),
            stockAdjustmentDao = get(),
            reader = get(),
            stockTracking = get(),
            transactionRunner = get(),
            resolver = get(),
            reconciler = get(),
            timeProvider = get(),
        )
    }
    single { StockPredictionEngine() }
    single { StockReader(get(), get(), get(), get(), get(), get()) }
    single { StockAlerts(get(), get(), get(), get(), get()) }
    single { CycleTransitionPlanner(get(), get()) }
    // Reliability surfacing combines missed doses with platform-specific flags.
    single { MissedDoseDetector(get(), get(), get(), get(), get(), get()) }
    single { ReliabilityStateProvider(get(), get()) }
    single { me.juliana.hellomeds.data.backup.BackupExportService(get(), get(), get(), get(), get(), get(), get()) }
    single {
        me.juliana.hellomeds.data.backup.BackupImportService(
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
        )
    }
    single { me.juliana.hellomeds.data.backup.AutoBackupService(get(), get(), get(), get()) }
    single {
        me.juliana.hellomeds.data.support.BugReportService(
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
        )
    }

    // Repositories (param counts match constructors)
    single { DoseRecorder(get()) }
    single { ScheduleEditor(get(), get(), get(), get(), get(), get(), get(), get()) }
    single { MedicationRepository(get(), get(), get(), get(), get(), get()) } // 6 params
    single { ScheduleRepository(get(), get(), get()) }
    single {
        MedicationHistoryRepository(
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
        )
    } // 6 params
    single {
        StockTrackingRepository(
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
        )
    } // 8 params
    single { ImportanceLabelRepository(get(), get(), get()) } // 3 params
}
