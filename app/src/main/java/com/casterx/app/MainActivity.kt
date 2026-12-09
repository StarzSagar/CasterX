package com.casterx.app

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.viewmodel.compose.viewModel
import com.casterx.app.ui.screens.HomeScreen
import com.casterx.app.ui.theme.CasterXTheme
import com.casterx.app.ui.viewmodel.HomeViewModel

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CasterXTheme {
                val homeViewModel: HomeViewModel = viewModel()
                HomeScreen(viewModel = homeViewModel)
            }
        }
    }
}
