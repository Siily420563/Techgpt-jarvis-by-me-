package com.jarvis.assistant.ui.memory

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.jarvis.assistant.R
import com.jarvis.assistant.data.memory.MemoryEntity
import com.jarvis.assistant.databinding.ItemMemoryBinding

class MemoryAdapter(
    private val onEdit: (MemoryEntity) -> Unit,
    private val onDelete: (MemoryEntity) -> Unit
) : ListAdapter<MemoryEntity, MemoryAdapter.MemoryViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MemoryViewHolder {
        val binding = ItemMemoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return MemoryViewHolder(binding)
    }

    override fun onBindViewHolder(holder: MemoryViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class MemoryViewHolder(private val binding: ItemMemoryBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: MemoryEntity) {
            binding.tvMemoryFact.text = item.rawText
            binding.tvMemoryDate.text = item.formattedDate
            binding.tvMemoryCategory.text = when (item.category) {
                MemoryEntity.CATEGORY_SKILLS -> "LEARNED SKILL (TEACH MODE)"
                MemoryEntity.CATEGORY_SESSION_BRIDGE -> "SESSION BRIDGE"
                else -> item.category.uppercase()
            }

            val context = binding.root.context
            val colorRes = when (item.category) {
                MemoryEntity.CATEGORY_SKILLS -> R.color.status_green
                MemoryEntity.CATEGORY_PREFERENCES -> R.color.primary_cyan
                MemoryEntity.CATEGORY_ROUTINES -> R.color.neon_blue
                MemoryEntity.CATEGORY_PERSONAL -> R.color.purple_glow
                MemoryEntity.CATEGORY_CONTACTS -> R.color.status_green
                MemoryEntity.CATEGORY_SESSION_BRIDGE -> R.color.neon_blue
                else -> R.color.status_amber
            }
            val color = ContextCompat.getColor(context, colorRes)
            binding.tvMemoryCategory.setTextColor(color)

            if (item.expiresAt != null) {
                binding.tvMemoryTemporal.visibility = android.view.View.VISIBLE
                binding.tvMemoryTemporal.text = "TEMP MOOD"
                binding.tvMemoryTemporal.setTextColor(ContextCompat.getColor(context, R.color.status_amber))
            } else if (item.temporalType.isNotBlank() && item.temporalType != MemoryEntity.TEMPORAL_GENERAL) {
                binding.tvMemoryTemporal.visibility = android.view.View.VISIBLE
                binding.tvMemoryTemporal.text = item.temporalType.uppercase()
                val temporalColorRes = when (item.temporalType) {
                    MemoryEntity.TEMPORAL_UPCOMING -> R.color.status_green
                    MemoryEntity.TEMPORAL_RECURRING -> R.color.primary_cyan
                    MemoryEntity.TEMPORAL_PAST -> R.color.text_muted
                    else -> R.color.neon_blue
                }
                binding.tvMemoryTemporal.setTextColor(ContextCompat.getColor(context, temporalColorRes))
            } else {
                binding.tvMemoryTemporal.visibility = android.view.View.GONE
            }

            if (!item.resolvedTime.isNullOrBlank()) {
                binding.tvResolvedTime.visibility = android.view.View.VISIBLE
                binding.tvResolvedTime.text = if (item.category == MemoryEntity.CATEGORY_SKILLS ||
                    item.category == MemoryEntity.CATEGORY_SESSION_BRIDGE
                ) {
                    item.resolvedTime
                } else {
                    "Target: ${item.resolvedTime}"
                }
            } else {
                binding.tvResolvedTime.visibility = android.view.View.GONE
            }

            binding.btnEditMemory.setOnClickListener { onEdit(item) }
            binding.btnDeleteMemory.setOnClickListener { onDelete(item) }
        }
    }

    companion object DiffCallback : DiffUtil.ItemCallback<MemoryEntity>() {
        override fun areItemsTheSame(oldItem: MemoryEntity, newItem: MemoryEntity): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: MemoryEntity, newItem: MemoryEntity): Boolean =
            oldItem == newItem
    }
}
