package com.github.kr328.clash.design.view

import android.content.Context
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import androidx.annotation.AttrRes
import androidx.core.view.updateLayoutParams
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.databinding.ComponentLargeActionLabelBinding
import com.github.kr328.clash.design.util.*
import com.google.android.material.card.MaterialCardView

class LargeActionCard @JvmOverloads constructor(
    context: Context,
    attributeSet: AttributeSet? = null,
    @AttrRes defStyleAttr: Int = 0
) : MaterialCardView(context, attributeSet, defStyleAttr) {
    private val binding = ComponentLargeActionLabelBinding
        .inflate(context.layoutInflater, this, true)

    var text: CharSequence?
        get() = binding.textView.text
        set(value) {
            binding.textView.text = value
        }

    /** 第二行（如节点名 / 配置名）。空时整行隐藏，不占位。 */
    var subtext: CharSequence?
        get() = binding.subtextView.text
        set(value) {
            binding.subtextView.text = value
            binding.subtextView.visibility =
                if (value.isNullOrBlank()) View.GONE else View.VISIBLE
        }

    /** 第三行（如已转发流量 / 剩余流量·到期）。空时整行隐藏，不占位。 */
    var subtext2: CharSequence?
        get() = binding.subtext2View.text
        set(value) {
            binding.subtext2View.text = value
            binding.subtext2View.visibility =
                if (value.isNullOrBlank()) View.GONE else View.VISIBLE
        }

    var icon: Drawable?
        get() = binding.iconView.background
        set(value) {
            binding.iconView.background = value
        }

    init {
        context.resolveClickableAttrs(attributeSet, defStyleAttr) {
            isFocusable = focusable(true)
            isClickable = clickable(true)
            foreground = foreground() ?: context.selectableItemBackground
        }

        context.theme.obtainStyledAttributes(
            attributeSet,
            R.styleable.LargeActionCard,
            defStyleAttr,
            0
        ).apply {
            try {
                icon = getDrawable(R.styleable.LargeActionCard_icon)
                text = getString(R.styleable.LargeActionCard_text)
                subtext = getString(R.styleable.LargeActionCard_subtext)
                subtext2 = getString(R.styleable.LargeActionCard_subtext2)
                if (getBoolean(R.styleable.LargeActionCard_compact, false)) {
                    val spacing = context.getPixels(R.dimen.main_split_card_content_spacing)
                    val iconSize = context.getPixels(R.dimen.main_split_card_icon_size)
                    binding.iconView.updateLayoutParams<LinearLayout.LayoutParams> {
                        width = iconSize
                        height = iconSize
                        marginStart = spacing
                        marginEnd = spacing
                    }
                    binding.textContainer.updateLayoutParams<LinearLayout.LayoutParams> {
                        marginEnd = spacing
                    }
                    binding.textView.maxLines = 2
                }
            } finally {
                recycle()
            }
        }

        minimumHeight = context.getPixels(R.dimen.large_action_card_min_height)
        radius = context.getPixels(R.dimen.large_action_card_radius).toFloat()
        elevation = context.getPixels(R.dimen.large_action_card_elevation).toFloat()
        setCardBackgroundColor(context.resolveThemedColor(com.google.android.material.R.attr.colorSurface))
    }
}
