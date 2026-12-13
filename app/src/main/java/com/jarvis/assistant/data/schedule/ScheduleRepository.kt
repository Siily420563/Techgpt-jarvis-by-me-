package com.jarvis.assistant.data.schedule

import kotlinx.coroutines.flow.Flow

class ScheduleRepository(private val scheduleDao: ScheduleDao) {

    fun getAllSchedulesFlow(): Flow<List<ScheduleEntity>> = scheduleDao.getAllSchedulesFlow()

    suspend fun getAllSchedules(): List<ScheduleEntity> = scheduleDao.getAllSchedules()

    suspend fun getPendingSchedules(): List<ScheduleEntity> = scheduleDao.getPendingSchedules()

    suspend fun getUpcomingSchedules(fromMillis: Long = System.currentTimeMillis()): List<ScheduleEntity> =
        scheduleDao.getUpcomingSchedules(fromMillis)

    suspend fun getSchedulesForDay(startOfDayMillis: Long, endOfDayMillis: Long): List<ScheduleEntity> =
        scheduleDao.getSchedulesForDay(startOfDayMillis, endOfDayMillis)

    suspend fun getScheduleById(id: Long): ScheduleEntity? = scheduleDao.getScheduleById(id)

    suspend fun searchSchedules(query: String): List<ScheduleEntity> = scheduleDao.searchSchedules(query)

    suspend fun insertSchedule(schedule: ScheduleEntity): Long = scheduleDao.insertSchedule(schedule)

    suspend fun updateSchedule(schedule: ScheduleEntity) = scheduleDao.updateSchedule(schedule)

    suspend fun setCompleted(id: Long, completed: Boolean) = scheduleDao.setCompleted(id, completed)

    suspend fun setNotified(id: Long, notified: Boolean) = scheduleDao.setNotified(id, notified)

    suspend fun deleteScheduleById(id: Long) = scheduleDao.deleteScheduleById(id)

    suspend fun deleteSchedulesByKeyword(keyword: String): Int = scheduleDao.deleteSchedulesByKeyword(keyword)

    suspend fun clearAll() = scheduleDao.clearAllSchedules()
}
