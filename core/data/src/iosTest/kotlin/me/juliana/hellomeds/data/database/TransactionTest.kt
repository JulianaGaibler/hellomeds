// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.database

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import me.juliana.hellomeds.data.database.entities.ImportanceLabel
import me.juliana.hellomeds.data.util.RoomTransactionRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class TransactionTest {

    @Test
    fun failedTransaction_leavesNothingBehind() = runTest {
        val database = createTestDatabase()
        val dao = database.importanceLabelDao()
        val label = ImportanceLabel(name = "Label", shouldRemind = true, isCritical = false, hasFollowUps = false)

        assertFails {
            RoomTransactionRunner(database).run {
                dao.insert(label)
                // Repositories read flows inside transactions, which must see the pending write.
                assertEquals(1, dao.getAll().first().size)
                error("abort")
            }
        }

        assertEquals(0, dao.getAll().first().size)
        database.close()
    }
}
