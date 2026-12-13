package com.jarvis.assistant.data.memory

import kotlinx.coroutines.flow.Flow

class MemoryRepository(private val memoryDao: MemoryDao) {

    fun getAllMemoriesFlow(): Flow<List<MemoryEntity>> = memoryDao.getAllMemoriesFlow()

    suspend fun getAllMemories(): List<MemoryEntity> = memoryDao.getAllMemories()

    suspend fun getMemoryById(id: Long): MemoryEntity? = memoryDao.getMemoryById(id)

    fun getMemoriesByCategoryFlow(category: String): Flow<List<MemoryEntity>> {
        return if (category == "All") {
            memoryDao.getAllMemoriesFlow()
        } else {
            memoryDao.getMemoriesByCategoryFlow(category)
        }
    }

    fun searchMemoriesFlow(query: String): Flow<List<MemoryEntity>> = memoryDao.searchMemoriesFlow(query)

    suspend fun searchMemories(query: String): List<MemoryEntity> = memoryDao.searchMemories(query)

    suspend fun getMemoriesByRuleType(ruleType: String): List<MemoryEntity> =
        memoryDao.getMemoriesByRuleType(ruleType)

    suspend fun getDueFollowUpMemories(nowMillis: Long): List<MemoryEntity> =
        memoryDao.getDueFollowUpMemories(nowMillis)

    suspend fun markMemoryResolved(id: Long, resolved: Boolean = true) {
        memoryDao.markMemoryResolved(id, resolved)
    }

    suspend fun saveMemory(
        rawText: String,
        category: String = MemoryEntity.CATEGORY_NOTES,
        key: String = "",
        value: String = "",
        temporalType: String = MemoryEntity.TEMPORAL_GENERAL,
        resolvedTime: String? = null,
        ruleType: String = MemoryEntity.RULE_TYPE_FACT,
        targetKey: String = "",
        preferredValue: String = "",
        followUpAt: Long? = null,
        isResolved: Boolean = false
    ): Long {
        val calculatedKey = key.ifBlank {
            rawText.take(30).trim()
        }
        val calculatedValue = value.ifBlank { rawText }

        val entity = MemoryEntity(
            category = category,
            key = calculatedKey,
            value = calculatedValue,
            rawText = rawText,
            temporalType = temporalType,
            resolvedTime = resolvedTime,
            ruleType = ruleType,
            targetKey = targetKey,
            preferredValue = preferredValue,
            followUpAt = followUpAt,
            isResolved = isResolved
        )
        return memoryDao.insertMemory(entity)
    }

    suspend fun insertEntity(memory: MemoryEntity): Long = memoryDao.insertMemory(memory)

    suspend fun getMemoriesByCategory(category: String): List<MemoryEntity> =
        memoryDao.getMemoriesByCategory(category)

    suspend fun getMemoriesByKey(key: String): List<MemoryEntity> =
        memoryDao.getMemoriesByKey(key)

    suspend fun getMemoriesByTemporalType(temporalType: String): List<MemoryEntity> =
        memoryDao.getMemoriesByTemporalType(temporalType)

    suspend fun updateMemory(memory: MemoryEntity) {
        memoryDao.updateMemory(memory)
    }

    suspend fun deleteMemoryById(id: Long) {
        memoryDao.deleteMemoryById(id)
    }

    suspend fun deleteMemoryByKey(key: String): Int {
        return memoryDao.deleteMemoryByKey(key)
    }

    suspend fun deleteMemoriesByIds(ids: List<Long>): Int {
        return if (ids.isEmpty()) 0 else memoryDao.deleteMemoriesByIds(ids)
    }

    suspend fun deleteMemoriesByKeyword(keyword: String): Int {
        return memoryDao.deleteMemoriesByKeyword(keyword)
    }

    suspend fun clearAll() {
        memoryDao.clearAllMemories()
    }
}
