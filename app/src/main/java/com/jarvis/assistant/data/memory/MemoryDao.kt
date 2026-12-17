package com.jarvis.assistant.data.memory

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface MemoryDao {

    @Query("SELECT * FROM memories ORDER BY timestamp DESC")
    fun getAllMemoriesFlow(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories ORDER BY timestamp DESC")
    suspend fun getAllMemories(): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE id = :id LIMIT 1")
    suspend fun getMemoryById(id: Long): MemoryEntity?

    @Query("SELECT * FROM memories WHERE category = :category ORDER BY timestamp DESC")
    fun getMemoriesByCategoryFlow(category: String): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories WHERE rawText LIKE '%' || :query || '%' OR `key` LIKE '%' || :query || '%' OR `value` LIKE '%' || :query || '%' OR targetKey LIKE '%' || :query || '%' OR preferredValue LIKE '%' || :query || '%' OR normalizedTokens LIKE '%' || :query || '%' ORDER BY timestamp DESC")
    fun searchMemoriesFlow(query: String): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories WHERE rawText LIKE '%' || :query || '%' OR `key` LIKE '%' || :query || '%' OR `value` LIKE '%' || :query || '%' OR targetKey LIKE '%' || :query || '%' OR preferredValue LIKE '%' || :query || '%' OR normalizedTokens LIKE '%' || :query || '%' ORDER BY timestamp DESC")
    suspend fun searchMemories(query: String): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE ruleType = :ruleType ORDER BY timestamp DESC")
    suspend fun getMemoriesByRuleType(ruleType: String): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE followUpAt IS NOT NULL AND isResolved = 0 AND followUpAt <= :nowMillis ORDER BY followUpAt ASC")
    suspend fun getDueFollowUpMemories(nowMillis: Long): List<MemoryEntity>

    @Query("UPDATE memories SET isResolved = :resolved WHERE id = :id")
    suspend fun markMemoryResolved(id: Long, resolved: Boolean = true)

    @Query("UPDATE memories SET lastAccessedAt = :nowMillis, accessCount = accessCount + 1 WHERE id = :id")
    suspend fun touchMemoryAccess(id: Long, nowMillis: Long)

    @Query("DELETE FROM memories WHERE expiresAt IS NOT NULL AND expiresAt <= :nowMillis")
    suspend fun deleteExpiredMemories(nowMillis: Long): Int

    @Query("SELECT * FROM memories WHERE category = :category AND timestamp >= :minTimestamp ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentByCategory(category: String, minTimestamp: Long, limit: Int): List<MemoryEntity>

    @Query("DELETE FROM memories WHERE category = :category")
    suspend fun deleteByCategory(category: String): Int

    @Query("SELECT COUNT(*) FROM memories WHERE category = :category")
    suspend fun countByCategory(category: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMemory(memory: MemoryEntity): Long

    @Update
    suspend fun updateMemory(memory: MemoryEntity)

    @Delete
    suspend fun deleteMemory(memory: MemoryEntity)

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun deleteMemoryById(id: Long)

    @Query("DELETE FROM memories WHERE rawText LIKE '%' || :keyword || '%' OR `key` LIKE '%' || :keyword || '%' OR `value` LIKE '%' || :keyword || '%' OR targetKey LIKE '%' || :keyword || '%'")
    suspend fun deleteMemoriesByKeyword(keyword: String): Int

    @Query("SELECT * FROM memories WHERE category = :category ORDER BY timestamp DESC")
    suspend fun getMemoriesByCategory(category: String): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE `key` = :key ORDER BY timestamp DESC")
    suspend fun getMemoriesByKey(key: String): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE temporalType = :temporalType ORDER BY timestamp DESC")
    suspend fun getMemoriesByTemporalType(temporalType: String): List<MemoryEntity>

    @Query("DELETE FROM memories WHERE `key` = :key")
    suspend fun deleteMemoryByKey(key: String): Int

    @Query("DELETE FROM memories WHERE id IN (:ids)")
    suspend fun deleteMemoriesByIds(ids: List<Long>): Int

    @Query("DELETE FROM memories")
    suspend fun clearAllMemories()
}
