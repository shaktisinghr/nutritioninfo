package com.example.nutritioninfo

import android.app.Application
import com.google.android.material.color.DynamicColors

class NutritionInfoApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
    }
}
