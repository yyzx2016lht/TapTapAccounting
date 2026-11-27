package com.taostudio.tapaccounting

import android.graphics.PorterDuff
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide

class BuiltInCategoryAdapter(
    private var items: List<BuiltInCategory>,
    private val onSelect: (BuiltInCategory) -> Unit,
    private val onMultiSelectionChanged: (List<BuiltInCategory>) -> Unit
) : RecyclerView.Adapter<BuiltInCategoryAdapter.VH>() {

    private var selectedIconUrl: String? = null
    private var isMultiSelect = false
    private var isInteractionEnabled = true
    private val multiSelection = BuiltInCategorySelection()

    fun updateList(newItems: List<BuiltInCategory>) {
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = items.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean {
                val a = items[oldPos]
                val b = newItems[newPos]
                return a.name == b.name && a.icon == b.icon
            }
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean {
                val a = items[oldPos]
                val b = newItems[newPos]
                val selectedA = if (isMultiSelect) multiSelection.isSelected(a) else a.icon == selectedIconUrl
                val selectedB = if (isMultiSelect) multiSelection.isSelected(b) else b.icon == selectedIconUrl
                return a == b && selectedA == selectedB
            }
        })
        items = newItems
        diff.dispatchUpdatesTo(this)
    }

    fun setSelectedIcon(iconUrl: String?) {
        val oldIconUrl = selectedIconUrl
        selectedIconUrl = iconUrl
        notifyItemsWithIcons(oldIconUrl, iconUrl)
    }

    fun setMultiSelect(enabled: Boolean) {
        isMultiSelect = enabled
        multiSelection.clear()
        notifyDataSetChanged()
        onMultiSelectionChanged(emptyList())
    }

    fun setInteractionEnabled(enabled: Boolean) {
        isInteractionEnabled = enabled
    }

    inner class VH(v: View) : RecyclerView.ViewHolder(v) {
        val iv: ImageView = v.findViewById(R.id.iv_built_in_icon)
        val tv: TextView = v.findViewById(R.id.tv_built_in_name)
        val container: View = v.findViewById(R.id.layout_item_container)
        val iconWrap: View = v.findViewById(R.id.layout_icon_wrap)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_built_in_category, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.tv.text = item.name
        Glide.with(holder.itemView)
            .load(CategoryIcons.resolveDisplayIcon(holder.itemView.context, item.icon, item.name))
            .into(holder.iv)

        val isSelected = if (isMultiSelect) {
            multiSelection.isSelected(item)
        } else {
            item.icon == selectedIconUrl
        }
        val ctx = holder.itemView.context
        if (isSelected) {
            val brandColor = ContextCompat.getColor(ctx, R.color.brand_primary)
            holder.container.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            holder.iconWrap.setBackgroundResource(R.drawable.bg_category_icon_dot_selected)
            holder.iv.setColorFilter(brandColor, PorterDuff.Mode.SRC_IN)
            holder.tv.setTextColor(brandColor)
        } else {
            holder.container.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            holder.iconWrap.background = null
            holder.iv.setColorFilter(ContextCompat.getColor(ctx, R.color.text_secondary), PorterDuff.Mode.SRC_IN)
            holder.tv.setTextColor(ContextCompat.getColor(ctx, R.color.text_tertiary))
        }

        holder.itemView.setOnClickListener {
            if (!isInteractionEnabled) return@setOnClickListener

            if (isMultiSelect) {
                multiSelection.toggle(item)
                onMultiSelectionChanged(multiSelection.selectedItems())
                notifyItemsWithNames(item.name.trim())
            } else {
                val oldIconUrl = selectedIconUrl
                selectedIconUrl = item.icon
                onSelect(item)
                notifyItemsWithIcons(oldIconUrl, item.icon)
            }
        }
    }

    override fun getItemCount() = items.size

    private fun notifyItemsWithNames(vararg names: String) {
        val changedNames = names.toSet()
        items.forEachIndexed { index, item ->
            if (item.name.trim() in changedNames) notifyItemChanged(index)
        }
    }

    private fun notifyItemsWithIcons(vararg icons: String?) {
        val changedIcons = icons.toSet()
        items.forEachIndexed { index, item ->
            if (item.icon in changedIcons) notifyItemChanged(index)
        }
    }
}
