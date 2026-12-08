package com.theveloper.pixelplay.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.theveloper.pixelplay.data.jellyfin.JellyfinRepository
import com.theveloper.pixelplay.data.navidrome.NavidromeRepository
import com.theveloper.pixelplay.data.netease.NeteaseRepository
import com.theveloper.pixelplay.data.qqmusic.QqMusicRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * Lightweight, side-effect-free ViewModel used by HomeScreen to check streaming provider
 * login states without instantiating full dashboard ViewModels (which trigger library/playlist
 * network syncs on init and slow down app launch).
 */
@HiltViewModel
class StreamingProviderLoginViewModel @Inject constructor(
    neteaseRepository: NeteaseRepository,
    qqMusicRepository: QqMusicRepository,
    navidromeRepository: NavidromeRepository,
    jellyfinRepository: JellyfinRepository
) : ViewModel() {

    val isNeteaseLoggedIn: StateFlow<Boolean> = neteaseRepository.isLoggedInFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    val isQqMusicLoggedIn: StateFlow<Boolean> = qqMusicRepository.isLoggedInFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    val isNavidromeLoggedIn: StateFlow<Boolean> = navidromeRepository.isLoggedInFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    val isJellyfinLoggedIn: StateFlow<Boolean> = jellyfinRepository.isLoggedInFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)
}
