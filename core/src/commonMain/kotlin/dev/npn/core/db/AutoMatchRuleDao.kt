package dev.npn.core.db

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface AutoMatchRuleDao {
    @Query("SELECT * FROM auto_match_rules ORDER BY position, id")
    fun observeAll(): Flow<List<AutoMatchRuleEntity>>

    @Query("SELECT * FROM auto_match_rules ORDER BY position, id")
    suspend fun getAll(): List<AutoMatchRuleEntity>

    @Upsert
    suspend fun upsertAll(rules: List<AutoMatchRuleEntity>)

    /**
     * Replace this mirror of the persisted rule list in one transaction, so the rules Room flow
     * sees a single invalidation rather than one per rule.
     */
    @Transaction
    suspend fun replaceAll(rules: List<AutoMatchRuleEntity>) {
        clearAll()
        if (rules.isNotEmpty()) upsertAll(rules)
    }

    @Query("DELETE FROM auto_match_rules")
    suspend fun clearAll()
}
