package com.example.nutritioninfo.ui

import android.content.Context
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.nutritioninfo.NutrientData
import com.example.nutritioninfo.R
import com.example.nutritioninfo.databinding.ItemNutrientRowBinding
import com.example.nutritioninfo.model.Nutrient
import com.example.nutritioninfo.model.NutrientSource
import com.example.nutritioninfo.scoring.TrafficLightEvaluator
import com.example.nutritioninfo.scoring.TrafficLightLevel
import java.util.Locale

internal data class NutrientRowItem(
    val nutrient: Nutrient,
    val data: NutrientData,
    val trafficLight: TrafficLightLevel?
)

internal class NutrientRowAdapter(
    private val onRowClick: (Nutrient, NutrientData) -> Unit
) : ListAdapter<NutrientRowItem, NutrientRowAdapter.ViewHolder>(DIFF_CALLBACK) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemNutrientRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(
        private val binding: ItemNutrientRowBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: NutrientRowItem) {
            val ctx = binding.root.context
            binding.nutrientNameText.text = ctx.getString(nutrientLabelRes(item.nutrient))
            binding.nutrientValueText.text = String.format(
                Locale.getDefault(),
                "%.1f %s",
                item.data.value,
                item.data.unit
            )

            // Provenance or low-confidence badge
            when {
                item.data.source == NutrientSource.AI_SUGGESTED -> {
                    binding.nutrientBadgeText.visibility = View.VISIBLE
                    binding.nutrientBadgeText.setText(R.string.badge_ai_suggested)
                    binding.nutrientBadgeText.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.badge_ai_bg)
                    )
                }
                item.data.source == NutrientSource.USER_EDITED -> {
                    binding.nutrientBadgeText.visibility = View.VISIBLE
                    binding.nutrientBadgeText.setText(R.string.badge_user_edited)
                    binding.nutrientBadgeText.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.badge_edited_bg)
                    )
                }
                item.data.confidence < 0.75f -> {
                    binding.nutrientBadgeText.visibility = View.VISIBLE
                    binding.nutrientBadgeText.setText(R.string.badge_low_confidence)
                    binding.nutrientBadgeText.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.badge_low_conf_bg)
                    )
                }
                else -> {
                    binding.nutrientBadgeText.visibility = View.GONE
                }
            }

            // UK FSA Traffic Light chip
            when (item.trafficLight) {
                TrafficLightLevel.LOW -> {
                    binding.trafficLightBadge.visibility = View.VISIBLE
                    binding.trafficLightBadge.setText(R.string.traffic_low)
                    binding.trafficLightBadge.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.traffic_low_bg)
                    )
                    binding.trafficLightBadge.setTextColor(
                        ContextCompat.getColor(ctx, R.color.traffic_light_text_on_dark)
                    )
                }
                TrafficLightLevel.MEDIUM -> {
                    binding.trafficLightBadge.visibility = View.VISIBLE
                    binding.trafficLightBadge.setText(R.string.traffic_med)
                    binding.trafficLightBadge.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.traffic_med_bg)
                    )
                    binding.trafficLightBadge.setTextColor(
                        ContextCompat.getColor(ctx, R.color.traffic_light_text_on_amber)
                    )
                }
                TrafficLightLevel.HIGH -> {
                    binding.trafficLightBadge.visibility = View.VISIBLE
                    binding.trafficLightBadge.setText(R.string.traffic_high)
                    binding.trafficLightBadge.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.traffic_high_bg)
                    )
                    binding.trafficLightBadge.setTextColor(
                        ContextCompat.getColor(ctx, R.color.traffic_light_text_on_dark)
                    )
                }
                null -> {
                    binding.trafficLightBadge.visibility = View.GONE
                }
            }

            binding.root.setOnClickListener {
                onRowClick(item.nutrient, item.data)
            }
        }
    }

    companion object {
        @StringRes
        fun nutrientLabelRes(nutrient: Nutrient): Int = when (nutrient) {
            Nutrient.ENERGY -> R.string.nutrient_energy
            Nutrient.FAT -> R.string.nutrient_fat
            Nutrient.SATURATED_FAT -> R.string.nutrient_saturated_fat
            Nutrient.TRANS_FAT -> R.string.nutrient_trans_fat
            Nutrient.CARBOHYDRATE -> R.string.nutrient_carbohydrate
            Nutrient.SUGARS -> R.string.nutrient_sugars
            Nutrient.ADDED_SUGARS -> R.string.nutrient_added_sugars
            Nutrient.PROTEIN -> R.string.nutrient_protein
            Nutrient.FIBRE -> R.string.nutrient_fibre
            Nutrient.SALT -> R.string.nutrient_salt
            Nutrient.SODIUM -> R.string.nutrient_sodium
        }

        fun localizedName(context: Context, nutrient: Nutrient): String =
            context.getString(nutrientLabelRes(nutrient))

        fun buildRows(nutrients: Map<String, NutrientData>, isLiquid: Boolean): List<NutrientRowItem> {
            return Nutrient.displayOrder.mapNotNull { nutrient ->
                val data = nutrients[nutrient.displayName] ?: return@mapNotNull null
                NutrientRowItem(
                    nutrient = nutrient,
                    data = data,
                    trafficLight = TrafficLightEvaluator.evaluate(nutrient, data.value, isLiquid)
                )
            }
        }

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<NutrientRowItem>() {
            override fun areItemsTheSame(oldItem: NutrientRowItem, newItem: NutrientRowItem): Boolean =
                oldItem.nutrient == newItem.nutrient

            override fun areContentsTheSame(oldItem: NutrientRowItem, newItem: NutrientRowItem): Boolean =
                oldItem == newItem
        }
    }
}
