package me.weishu.kernelsu.data.repository

import me.weishu.kernelsu.data.model.AppInfo

interface SuperUserRepository {
    suspend fun getAppList(): Result<Pair<List<AppInfo>, List<Int>>>
    fun loadAppDetails(app: AppInfo): AppInfo
    suspend fun refreshProfiles(currentApps: List<AppInfo>): Result<List<AppInfo>>
}
