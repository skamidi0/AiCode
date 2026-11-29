package com.aicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import com.aicode.feature.reverse.ReverseToolsInstaller
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class ReverseToolsViewModel @Inject constructor(
    val installer: ReverseToolsInstaller
) : ViewModel()
