package com.jarvis.assistant.data.schedule

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface ScheduleDao {

    @Query("SELECT * FROM schedules ORDER BY isCompleted ASC, scheduledTimeMillis ASC")
    fun getAllSchedulesFlow(): Flow<List<ScheduleEntity>>

    @Query("SELECT * FROM schedules ORDER BY isCompleted ASC, scheduledTimeMillis ASC")
    suspend fun getAllSchedules(): List<ScheduleEntity>

    @Query("SELECT * FROM schedules WHERE isCompleted = 0 ORDER BY scheduledTimeMillis ASC")
    suspend fun getPendingSchedules(): List<ScheduleEntity>

    @Query("SELECT * FROM schedules WHERE isCompleted = 0 AND scheduledTimeMillis >= :fromMillis ORDER BY scheduledTimeMillis ASC")
    suspend fun getUpcomingSchedules(fromMillis: Long): List<ScheduleEntity>

    @Query("SELECT * FROM schedules WHERE scheduledTimeMillis BETWEEN :startOfDayMillis AND :endOfDayMillis ORDER BY scheduledTimeMillis ASC")
    suspend fun getSchedulesForDay(startOfDayMillis: Long, endOfDayMillis: Long): List<ScheduleEntity>

    @Query("SELECT * FROM schedules WHERE id = :id LIMIT 1")
    suspend fun getScheduleById(id: Long): ScheduleEntity?

    @Query("SELECT * FROM schedules WHERE title LIKE '%' || :query || '%' OR description LIKE '%' || :query || '%' ORDER BY scheduledTimeMillis ASC")
    suspend fun searchSchedules(query: String): List<ScheduleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSchedule(schedule: ScheduleEntity): Long

    @Update
    suspend fun updateSchedule(schedule: ScheduleEntity)

    @Query("UPDATE schedules SET isCompleted = :completed WHERE id = :id")
    suspend fun setCompleted(id: Long, completed: Boolean)

    @Query("UPDATE schedules SET isNotified = :notified WHERE id = :id")
    suspend fun setNotified(id: Long, notified: Boolean)

    @Query("DELETE FROM schedules WHERE id = :id")
    suspend fun deleteScheduleById(id: Long)

    @Query("DELETE FROM schedules WHERE title LIKE '%' || :keyword || '%'")
    suspend fun deleteSchedulesByKeyword(keyword: String): Int

    @Query("DELETE FROM schedules")
    suspend fun clearAllSchedules()
}
