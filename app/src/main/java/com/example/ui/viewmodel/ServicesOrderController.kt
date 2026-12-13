package com.example.ui.viewmodel

import com.example.data.model.CommentOrderMode
import com.example.data.model.IgProfile
import com.example.data.model.IgSession
import com.example.data.model.IgUserItem
import com.example.data.model.OrderExecutionStatus
import com.example.data.model.PooledIgAccount
import com.example.data.model.ServicePackage
import com.example.data.model.ServiceType
import com.example.data.remote.InstagramApiException
import com.example.data.remote.InstagramUrlParser
import com.example.data.remote.formatSom
import com.example.data.repository.InstagramRepository
import com.example.util.safeRunCatching
import com.example.util.toUserFriendlyMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ServicesOrderController(
    private val repository: InstagramRepository,
    private val scope: CoroutineScope,
    private val getCurrentSession: () -> IgSession?,
    private val getCurrentBalance: () -> Long,
    private val updateBalanceLocally: (Long) -> Unit,
) {
    private val _state = MutableStateFlow(ServiceOrderUiState())
    val state: StateFlow<ServiceOrderUiState> = _state.asStateFlow()

    private var followSearchJob: Job? = null
    private var orderJob: Job? = null

    private var activeOrderPriceSom: Long = 0L
    private var activeOrderSessionUserId: String = ""
    private var activeOrderMediaId: String = ""
    private var activeOrderShortCode: String = ""
    private val likedAccountsForActiveOrder = mutableListOf<PooledIgAccount>()

    private val emojiPool = listOf(
        "❤️", "🔥", "👏", "😍", "👍", "✨", "💯", "🙌", "🎉", "🤩", "💥", "👌", "🫶", "🚀",
    )

    fun openService(type: ServiceType) {
        if (orderJob?.isActive == true) {
            _state.update { it.copy(selectedServiceType = type) }
            return
        }
        _state.value = ServiceOrderUiState(selectedServiceType = type)
    }

    fun closeServiceDetail() {
        if (orderJob?.isActive == true) return
        followSearchJob?.cancel()
        _state.value = ServiceOrderUiState()
    }

    fun selectPackage(pkg: ServicePackage) {
        if (orderJob?.isActive == true) return
        val balance = getCurrentBalance()
        if (balance < pkg.priceSom) {
            _state.update {
                it.copy(
                    selectedPackage = null,
                    balanceError = "Mablag' yetarli emas (Balans: ${formatSom(balance)}, kerak: ${formatSom(pkg.priceSom)})",
                )
            }
            return
        }
        _state.update {
            it.copy(
                selectedPackage = pkg,
                balanceError = null,
                targetInput = "",
                targetSearchMessage = null,
                foundMedia = null,
                autoSearchProfiles = emptyList(),
                selectedFollowTarget = null,
                commentMode = CommentOrderMode.AUTO_EMOJI,
                manualComments = List(pkg.quantity) { "" },
                executionStatus = OrderExecutionStatus.IDLE,
                statusMessage = "",
                completedCount = 0,
                targetCount = pkg.quantity,
                countdownSeconds = 0,
                canCancel = false,
            )
        }
    }

    fun clearSelectedPackage() {
        if (orderJob?.isActive == true) return
        followSearchJob?.cancel()
        val type = _state.value.selectedServiceType
        _state.value = ServiceOrderUiState(selectedServiceType = type)
    }

    fun updateTargetInput(input: String) {
        _state.update {
            it.copy(
                targetInput = input,
                targetSearchMessage = null,
                foundMedia = null,
                selectedFollowTarget = null,
                balanceError = null,
            )
        }
        if (_state.value.selectedServiceType == ServiceType.FOLLOWERS) {
            triggerLiveFollowProfileSearch(input)
        }
    }

    private fun triggerLiveFollowProfileSearch(rawInput: String) {
        followSearchJob?.cancel()
        val trimmed = rawInput.trim()
        if (trimmed.length < 2) {
            _state.update { it.copy(autoSearchProfiles = emptyList(), isSearchingTarget = false) }
            return
        }
        followSearchJob = scope.launch {
            delay(400)
            _state.update { it.copy(isSearchingTarget = true, targetSearchMessage = "Qidirilmoqda...") }
            val session = getCurrentSession()
            val results = mutableListOf<IgUserItem>()

            val extracted = InstagramUrlParser.extractUsername(trimmed)
            if (extracted != null) {
                safeRunCatching {
                    repository.fetchTargetProfile(extracted, session)
                }.onSuccess { profile ->
                    results.add(
                        IgUserItem(
                            userId = profile.userId,
                            username = profile.username,
                            fullName = profile.fullName,
                            profilePicUrl = profile.profilePicUrl,
                            isVerified = profile.isVerified,
                            isPrivate = profile.isPrivate,
                        )
                    )
                }
            }

            if (session != null && !trimmed.contains("instagram.com", ignoreCase = true)) {
                safeRunCatching {
                    repository.searchUsers(trimmed.removePrefix("@"), session)
                }.onSuccess { searched ->
                    searched.forEach { u ->
                        if (results.none { it.userId == u.userId }) {
                            results.add(u)
                        }
                    }
                }
            }

            _state.update {
                it.copy(
                    isSearchingTarget = false,
                    autoSearchProfiles = results.take(10),
                    targetSearchMessage = if (results.isEmpty()) "Profil topilmadi" else null,
                )
            }
        }
    }

    fun selectFollowUser(user: IgUserItem) {
        followSearchJob?.cancel()
        _state.update {
            it.copy(
                isSearchingTarget = true,
                targetInput = "@${user.username}",
                autoSearchProfiles = emptyList(),
                targetSearchMessage = "Profil tanlandi: @${user.username}",
            )
        }
        scope.launch {
            val session = getCurrentSession()
            val profile = safeRunCatching {
                repository.fetchTargetProfile(user.username, session)
            }.getOrElse {
                IgProfile(
                    userId = user.userId,
                    username = user.username,
                    fullName = user.fullName,
                    biography = "",
                    profilePicUrl = user.profilePicUrl,
                    isVerified = user.isVerified,
                    isPrivate = user.isPrivate,
                    followersCount = 0,
                    followingCount = 0,
                    postsCount = 0,
                )
            }
            _state.update {
                it.copy(
                    isSearchingTarget = false,
                    selectedFollowTarget = profile,
                    executionStatus = OrderExecutionStatus.TARGET_FOUND,
                    targetSearchMessage = "Profil topildi: @${profile.username}",
                )
            }
        }
    }

    fun searchVideoMedia() {
        val url = _state.value.targetInput.trim()
        if (url.isBlank()) {
            _state.update { it.copy(targetSearchMessage = "Video havolasini kiriting") }
            return
        }
        scope.launch {
            _state.update {
                it.copy(
                    isSearchingTarget = true,
                    foundMedia = null,
                    executionStatus = OrderExecutionStatus.SEARCHING_TARGET,
                    targetSearchMessage = "Video qidirilmoqda...",
                )
            }
            safeRunCatching {
                repository.resolveMediaTarget(url, getCurrentSession())
            }.onSuccess { media ->
                _state.update {
                    it.copy(
                        isSearchingTarget = false,
                        foundMedia = media,
                        executionStatus = OrderExecutionStatus.TARGET_FOUND,
                        targetSearchMessage = "Video topildi",
                    )
                }
            }.onFailure { e ->
                _state.update {
                    it.copy(
                        isSearchingTarget = false,
                        foundMedia = null,
                        executionStatus = OrderExecutionStatus.IDLE,
                        targetSearchMessage = e.toUserFriendlyMessage("Video topilmadi. Havolani tekshiring."),
                    )
                }
            }
        }
    }

    fun setCommentMode(mode: CommentOrderMode) {
        if (orderJob?.isActive == true) return
        _state.update { it.copy(commentMode = mode) }
    }

    fun updateManualComment(index: Int, value: String) {
        _state.update { cur ->
            val mutable = cur.manualComments.toMutableList()
            if (index in mutable.indices) {
                mutable[index] = value
            }
            cur.copy(manualComments = mutable)
        }
    }

    fun startOrder() {
        val session = getCurrentSession() ?: return
        val pkg = _state.value.selectedPackage ?: return
        if (orderJob?.isActive == true) return

        when (pkg.serviceType) {
            ServiceType.VIDEO_LIKE -> startVideoLikeOrder(session, pkg)
            ServiceType.FOLLOWERS -> startFollowersOrder(session, pkg)
            ServiceType.COMMENTS -> startCommentsOrder(session, pkg)
        }
    }

    private fun startVideoLikeOrder(session: IgSession, pkg: ServicePackage) {
        val url = _state.value.targetInput.trim()
        if (url.isBlank()) {
            _state.update { it.copy(targetSearchMessage = "Video havolasini kiriting") }
            return
        }

        orderJob = scope.launch {
            // 1. Search video first if not yet resolved
            var media = _state.value.foundMedia
            if (media == null) {
                _state.update {
                    it.copy(
                        isSearchingTarget = true,
                        executionStatus = OrderExecutionStatus.SEARCHING_TARGET,
                        targetSearchMessage = "Video qidirilmoqda...",
                    )
                }
                media = safeRunCatching {
                    repository.resolveMediaTarget(url, session)
                }.getOrElse { e ->
                    _state.update {
                        it.copy(
                            isSearchingTarget = false,
                            executionStatus = OrderExecutionStatus.FAILED,
                            targetSearchMessage = e.toUserFriendlyMessage("Video topilmadi"),
                        )
                    }
                    return@launch
                }
                _state.update {
                    it.copy(
                        isSearchingTarget = false,
                        foundMedia = media,
                        executionStatus = OrderExecutionStatus.TARGET_FOUND,
                        targetSearchMessage = "Video topildi",
                    )
                }
            }

            // 2. Verify and deduct balance via Firebase
            val nextBalance = safeRunCatching {
                repository.deductUserBalance(session.userId, pkg.priceSom)
            }.getOrElse { e ->
                _state.update {
                    it.copy(
                        executionStatus = OrderExecutionStatus.FAILED,
                        balanceError = e.toUserFriendlyMessage("Mablag' yetarli emas"),
                    )
                }
                return@launch
            }
            updateBalanceLocally(nextBalance)
            repository.recordOrderCreated()

            activeOrderPriceSom = pkg.priceSom
            activeOrderSessionUserId = session.userId
            activeOrderMediaId = media.mediaId
            activeOrderShortCode = media.shortCode
            likedAccountsForActiveOrder.clear()

            _state.update {
                it.copy(
                    executionStatus = OrderExecutionStatus.RUNNING,
                    statusMessage = "Like bosilmoqda...",
                    completedCount = 0,
                    targetCount = pkg.quantity,
                    countdownSeconds = 0,
                    canCancel = true,
                    isCancelling = false,
                )
            }

            try {
                val pool = safeRunCatching { repository.fetchActivePooledAccounts() }.getOrDefault(emptyList())
                val attemptedIds = HashSet<String>()
                var completed = 0

                for (pooled in pool) {
                    if (!isActive || completed >= pkg.quantity) break
                    if (!attemptedIds.add(pooled.userId)) continue

                    for (sec in 5 downTo 1) {
                        if (!isActive) break
                        _state.update {
                            it.copy(
                                countdownSeconds = sec,
                                statusMessage = "Like bosilmoqda (${completed}/${pkg.quantity}) • ${sec}s",
                            )
                        }
                        repeat(5) {
                            if (!isActive) return@repeat
                            delay(200)
                        }
                    }
                    if (!isActive) break
                    _state.update { it.copy(countdownSeconds = 0) }

                    val likeRes = safeRunCatching {
                        repository.likeMediaStateless(media.mediaId, media.shortCode, pooled.toIgSession())
                    }
                    if (likeRes.isSuccess) {
                        val newlyLiked = likeRes.getOrDefault(false)
                        if (newlyLiked) {
                            likedAccountsForActiveOrder.add(pooled)
                            completed++
                            _state.update {
                                it.copy(
                                    completedCount = completed,
                                    statusMessage = "Like bosilmoqda ($completed/${pkg.quantity})",
                                )
                            }
                        } else {
                            _state.update {
                                it.copy(statusMessage = "@${pooled.username} avval like bosgan — boshqa hisob qidirilmoqda...")
                            }
                        }
                    } else {
                        val err = likeRes.exceptionOrNull() as? InstagramApiException
                        if (err?.isChallengeOrExpired == true) {
                            repository.markPooledAccountInactive(pooled.userId)
                        }
                    }
                }

                if (!isActive) return@launch

                if (completed >= pkg.quantity) {
                    repository.recordOrderCompleted()
                    likedAccountsForActiveOrder.clear()
                    _state.update {
                        it.copy(
                            executionStatus = OrderExecutionStatus.COMPLETED,
                            statusMessage = "Like bosilib tayyor! Buyurtma bajarildi.",
                            completedCount = completed,
                            countdownSeconds = 0,
                            canCancel = false,
                        )
                    }
                } else {
                    // Not enough unique accounts -> rollback likes and refund user balance
                    undoActiveLikes()
                    val refunded = safeRunCatching {
                        repository.refundUserBalance(session.userId, pkg.priceSom)
                    }.getOrElse { getCurrentBalance() }
                    updateBalanceLocally(refunded)
                    _state.update {
                        it.copy(
                            executionStatus = OrderExecutionStatus.COOLDOWN_24H,
                            statusMessage = "Yetarli noyob hisob topilmadi, mablag'ingiz qaytarildi. 24 soatdan keyin urinib ko'ring.",
                            completedCount = 0,
                            countdownSeconds = 0,
                            canCancel = false,
                        )
                    }
                }
            } catch (_: CancellationException) {
                // Handled by cancelActiveOrder()
            } catch (e: Exception) {
                undoActiveLikes()
                val refunded = safeRunCatching {
                    repository.refundUserBalance(session.userId, pkg.priceSom)
                }.getOrElse { getCurrentBalance() }
                updateBalanceLocally(refunded)
                _state.update {
                    it.copy(
                        executionStatus = OrderExecutionStatus.FAILED,
                        statusMessage = "${e.toUserFriendlyMessage("Buyurtmada xatolik")}. Mablag'ingiz qaytarildi.",
                        countdownSeconds = 0,
                        canCancel = false,
                    )
                }
            }
        }
    }

    fun cancelActiveOrder() {
        val wasRunning = orderJob?.isActive == true
        if (!wasRunning) return
        val mediaId = activeOrderMediaId
        val shortCode = activeOrderShortCode
        val price = activeOrderPriceSom
        val userId = activeOrderSessionUserId
        val likedCopy = likedAccountsForActiveOrder.toList()

        orderJob?.cancel()
        scope.launch {
            _state.update {
                it.copy(
                    isCancelling = true,
                    canCancel = false,
                    countdownSeconds = 0,
                    statusMessage = "Buyurtma bekor qilinmoqda, bosilgan likelar qaytarilmoqda...",
                )
            }
            withContext(NonCancellable) {
                for (acc in likedCopy) {
                    safeRunCatching {
                        repository.unlikeMediaStateless(mediaId, shortCode, acc.toIgSession())
                    }
                }
                likedAccountsForActiveOrder.clear()
                if (userId.isNotBlank() && price > 0L) {
                    val refunded = safeRunCatching {
                        repository.refundUserBalance(userId, price)
                    }.getOrElse { getCurrentBalance() }
                    updateBalanceLocally(refunded)
                }
            }
            _state.update {
                it.copy(
                    isCancelling = false,
                    executionStatus = OrderExecutionStatus.CANCELLED,
                    completedCount = 0,
                    statusMessage = "Buyurtma bekor qilindi va mablag'ingiz hisobga qaytarildi.",
                )
            }
        }
    }

    private suspend fun undoActiveLikes() {
        val likedCopy = likedAccountsForActiveOrder.toList()
        likedAccountsForActiveOrder.clear()
        withContext(NonCancellable) {
            for (acc in likedCopy) {
                safeRunCatching {
                    repository.unlikeMediaStateless(activeOrderMediaId, activeOrderShortCode, acc.toIgSession())
                }
            }
        }
    }

    private fun startFollowersOrder(session: IgSession, pkg: ServicePackage) {
        val input = _state.value.targetInput.trim()
        scope.launch {
            val target = _state.value.selectedFollowTarget ?: run {
                val username = InstagramUrlParser.extractUsername(input)
                if (username == null) {
                    _state.update { it.copy(targetSearchMessage = "Instagram username yoki havolasini tanlang") }
                    return@launch
                }
                _state.update { it.copy(isSearchingTarget = true, targetSearchMessage = "Profil qidirilmoqda...") }
                val fetched = safeRunCatching {
                    repository.fetchTargetProfile(username, session)
                }.getOrElse {
                    _state.update {
                        it.copy(isSearchingTarget = false, targetSearchMessage = "Profil topilmadi")
                    }
                    return@launch
                }
                _state.update { it.copy(isSearchingTarget = false, selectedFollowTarget = fetched) }
                fetched
            }

            if (target.userId.isBlank()) {
                _state.update { it.copy(targetSearchMessage = "Profil ID aniqlanmadi") }
                return@launch
            }

            val nextBalance = safeRunCatching {
                repository.deductUserBalance(session.userId, pkg.priceSom)
            }.getOrElse { e ->
                _state.update {
                    it.copy(
                        executionStatus = OrderExecutionStatus.FAILED,
                        balanceError = e.toUserFriendlyMessage("Mablag' yetarli emas"),
                    )
                }
                return@launch
            }
            updateBalanceLocally(nextBalance)
            repository.recordOrderCreated()

            orderJob = scope.launch {
                _state.update {
                    it.copy(
                        executionStatus = OrderExecutionStatus.RUNNING,
                        statusMessage = "@${target.username} uchun obunachilar yig'ilmoqda...",
                        completedCount = 0,
                        targetCount = pkg.quantity,
                        countdownSeconds = 0,
                        canCancel = false,
                    )
                }

                try {
                    val pool = safeRunCatching { repository.fetchActivePooledAccounts() }.getOrDefault(emptyList())
                    val alreadyUsedLocally = repository.getUsedFollowerIds(target.userId)
                    var completed = 0

                    for (pooled in pool) {
                        if (!isActive || completed >= pkg.quantity) break
                        if (pooled.userId == target.userId) continue
                        if (pooled.userId in alreadyUsedLocally) continue

                        val pooledSession = pooled.toIgSession()
                        val friendshipCheck = safeRunCatching {
                            repository.checkFriendshipStateless(target.userId, pooledSession)
                        }
                        val checkErr = friendshipCheck.exceptionOrNull() as? InstagramApiException
                        if (checkErr?.isChallengeOrExpired == true) {
                            repository.markPooledAccountInactive(pooled.userId)
                            continue
                        }
                        val status = friendshipCheck.getOrNull()
                        if (status != null && (status.following || status.outgoingRequest)) {
                            repository.recordUsedFollower(target.userId, pooled.userId)
                            _state.update {
                                it.copy(
                                    statusMessage = "@${pooled.username} allaqachon obuna — boshqa hisob topilmoqda...",
                                )
                            }
                            continue
                        }

                        for (sec in 5 downTo 1) {
                            if (!isActive) break
                            _state.update {
                                it.copy(
                                    countdownSeconds = sec,
                                    statusMessage = "Obuna qilinmoqda ($completed/${pkg.quantity}) • ${sec}s",
                                )
                            }
                            repeat(5) {
                                if (!isActive) return@repeat
                                delay(200)
                            }
                        }
                        if (!isActive) break
                        _state.update { it.copy(countdownSeconds = 0) }

                        val followRes = safeRunCatching {
                            repository.followUserStateless(target.userId, pooledSession)
                        }
                        if (followRes.isSuccess) {
                            repository.recordUsedFollower(target.userId, pooled.userId)
                            completed++
                            _state.update {
                                it.copy(
                                    completedCount = completed,
                                    statusMessage = "Obuna bo'lindi ($completed/${pkg.quantity})",
                                )
                            }
                        } else {
                            val fErr = followRes.exceptionOrNull() as? InstagramApiException
                            if (fErr?.isChallengeOrExpired == true) {
                                repository.markPooledAccountInactive(pooled.userId)
                            }
                        }
                    }

                    if (!isActive) return@launch

                    if (completed >= pkg.quantity) {
                        repository.recordOrderCompleted()
                        _state.update {
                            it.copy(
                                executionStatus = OrderExecutionStatus.COMPLETED,
                                statusMessage = "Obuna yig'ilib tayyor! Buyurtma bajarildi.",
                                completedCount = completed,
                                countdownSeconds = 0,
                            )
                        }
                    } else {
                        val refunded = safeRunCatching {
                            repository.refundUserBalance(session.userId, pkg.priceSom)
                        }.getOrElse { getCurrentBalance() }
                        updateBalanceLocally(refunded)
                        _state.update {
                            it.copy(
                                executionStatus = OrderExecutionStatus.COOLDOWN_24H,
                                statusMessage = "Obuna yig'ib bo'lmadi, 24 soatdan keyin urinib ko'ring. Mablag'ingiz qaytarildi.",
                                countdownSeconds = 0,
                            )
                        }
                    }
                } catch (_: CancellationException) {
                    val refunded = safeRunCatching {
                        repository.refundUserBalance(session.userId, pkg.priceSom)
                    }.getOrElse { getCurrentBalance() }
                    updateBalanceLocally(refunded)
                } catch (e: Exception) {
                    val refunded = safeRunCatching {
                        repository.refundUserBalance(session.userId, pkg.priceSom)
                    }.getOrElse { getCurrentBalance() }
                    updateBalanceLocally(refunded)
                    _state.update {
                        it.copy(
                            executionStatus = OrderExecutionStatus.FAILED,
                            statusMessage = "${e.toUserFriendlyMessage("Buyurtmada xatolik")}. Mablag'ingiz qaytarildi.",
                            countdownSeconds = 0,
                        )
                    }
                }
            }
        }
    }

    private fun startCommentsOrder(session: IgSession, pkg: ServicePackage) {
        val url = _state.value.targetInput.trim()
        if (url.isBlank()) {
            _state.update { it.copy(targetSearchMessage = "Video havolasini kiriting") }
            return
        }
        val mode = _state.value.commentMode
        val commentsToSend = if (mode == CommentOrderMode.MANUAL) {
            val entered = _state.value.manualComments.map { it.trim() }
            if (entered.size < pkg.quantity || entered.any { it.isBlank() }) {
                _state.update { it.copy(targetSearchMessage = "Barcha ${pkg.quantity} ta izoh maydonini to'ldiring") }
                return
            }
            entered.take(pkg.quantity)
        } else {
            List(pkg.quantity) {
                val count = (3..7).random()
                (1..count).joinToString("") { emojiPool.random() }
            }
        }

        orderJob = scope.launch {
            var media = _state.value.foundMedia
            if (media == null) {
                _state.update {
                    it.copy(
                        isSearchingTarget = true,
                        executionStatus = OrderExecutionStatus.SEARCHING_TARGET,
                        targetSearchMessage = "Video qidirilmoqda...",
                    )
                }
                media = safeRunCatching {
                    repository.resolveMediaTarget(url, session)
                }.getOrElse { e ->
                    _state.update {
                        it.copy(
                            isSearchingTarget = false,
                            executionStatus = OrderExecutionStatus.FAILED,
                            targetSearchMessage = e.toUserFriendlyMessage("Video topilmadi"),
                        )
                    }
                    return@launch
                }
                _state.update {
                    it.copy(
                        isSearchingTarget = false,
                        foundMedia = media,
                        executionStatus = OrderExecutionStatus.TARGET_FOUND,
                        targetSearchMessage = "Video topildi",
                    )
                }
            }

            val nextBalance = safeRunCatching {
                repository.deductUserBalance(session.userId, pkg.priceSom)
            }.getOrElse { e ->
                _state.update {
                    it.copy(
                        executionStatus = OrderExecutionStatus.FAILED,
                        balanceError = e.toUserFriendlyMessage("Mablag' yetarli emas"),
                    )
                }
                return@launch
            }
            updateBalanceLocally(nextBalance)
            repository.recordOrderCreated()

            _state.update {
                it.copy(
                    executionStatus = OrderExecutionStatus.RUNNING,
                    statusMessage = "Izohlar yuborilmoqda...",
                    completedCount = 0,
                    targetCount = pkg.quantity,
                    countdownSeconds = 0,
                    canCancel = false,
                )
            }

            try {
                val pool = safeRunCatching { repository.fetchActivePooledAccounts() }
                    .getOrDefault(emptyList())
                    .toMutableList()
                if (pool.isEmpty()) {
                    val refunded = safeRunCatching {
                        repository.refundUserBalance(session.userId, pkg.priceSom)
                    }.getOrElse { getCurrentBalance() }
                    updateBalanceLocally(refunded)
                    _state.update {
                        it.copy(
                            executionStatus = OrderExecutionStatus.FAILED,
                            statusMessage = "Faol hisoblar topilmadi. Mablag'ingiz qaytarildi.",
                        )
                    }
                    return@launch
                }

                var completed = 0
                var poolIdx = 0
                while (isActive && completed < pkg.quantity && pool.isNotEmpty()) {
                    val pooled = pool[poolIdx % pool.size]
                    poolIdx++

                    for (sec in 5 downTo 1) {
                        if (!isActive) break
                        _state.update {
                            it.copy(
                                countdownSeconds = sec,
                                statusMessage = "Izoh yozilmoqda ($completed/${pkg.quantity}) • ${sec}s",
                            )
                        }
                        repeat(5) {
                            if (!isActive) return@repeat
                            delay(200)
                        }
                    }
                    if (!isActive) break
                    _state.update { it.copy(countdownSeconds = 0) }

                    val commentText = commentsToSend[completed]
                    val res = safeRunCatching {
                        repository.commentOnMediaStateless(
                            media.mediaId,
                            media.shortCode,
                            commentText,
                            pooled.toIgSession(),
                        )
                    }
                    if (res.isSuccess) {
                        completed++
                        _state.update {
                            it.copy(
                                completedCount = completed,
                                statusMessage = "Izoh yozilmoqda ($completed/${pkg.quantity})",
                            )
                        }
                    } else {
                        val err = res.exceptionOrNull() as? InstagramApiException
                        if (err?.isChallengeOrExpired == true) {
                            repository.markPooledAccountInactive(pooled.userId)
                            pool.removeAll { it.userId == pooled.userId }
                        } else if (pool.size <= 1) {
                            break
                        }
                    }
                }

                if (!isActive) return@launch

                if (completed >= pkg.quantity) {
                    repository.recordOrderCompleted()
                    _state.update {
                        it.copy(
                            executionStatus = OrderExecutionStatus.COMPLETED,
                            statusMessage = "Barcha izohlar muvaffaqiyatli yuborildi!",
                            completedCount = completed,
                            countdownSeconds = 0,
                        )
                    }
                } else {
                    val refunded = safeRunCatching {
                        repository.refundUserBalance(session.userId, pkg.priceSom)
                    }.getOrElse { getCurrentBalance() }
                    updateBalanceLocally(refunded)
                    _state.update {
                        it.copy(
                            executionStatus = OrderExecutionStatus.FAILED,
                            statusMessage = "Izoh yuborish to'xtadi. Mablag'ingiz qaytarildi.",
                            countdownSeconds = 0,
                        )
                    }
                }
            } catch (_: CancellationException) {
                val refunded = safeRunCatching {
                    repository.refundUserBalance(session.userId, pkg.priceSom)
                }.getOrElse { getCurrentBalance() }
                updateBalanceLocally(refunded)
            } catch (e: Exception) {
                val refunded = safeRunCatching {
                    repository.refundUserBalance(session.userId, pkg.priceSom)
                }.getOrElse { getCurrentBalance() }
                updateBalanceLocally(refunded)
                _state.update {
                    it.copy(
                        executionStatus = OrderExecutionStatus.FAILED,
                        statusMessage = "${e.toUserFriendlyMessage("Izoh yuborishda xatolik")}. Mablag'ingiz qaytarildi.",
                        countdownSeconds = 0,
                    )
                }
            }
        }
    }
}
