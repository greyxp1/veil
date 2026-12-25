package io.github.greyxp1.veil

import android.content.Context
import android.view.View
import androidx.annotation.AttrRes
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.google.android.material.color.MaterialColors
import com.google.android.material.motion.MotionUtils
import com.google.android.material.R as M

/** A button of the floating toolbar, showing its [label] when it has no [icon]. */
data class Action(val id: Int, val label: String, val icon: Int = 0)

fun Context.color(@AttrRes attr: Int) = MaterialColors.getColor(this, attr, 0)

fun Context.springForce(): SpringForce =
    MotionUtils.resolveThemeSpringForce(this, M.attr.motionSpringDefaultSpatial, M.style.Motion_Material3_Spring_Expressive_Default_Spatial)

/** Springs [property] to [value] from wherever it is, replacing the animation it already had under [key]. */
fun View.spring(key: Int, property: DynamicAnimation.ViewProperty, value: Float) {
    val spring = getTag(key) as? SpringAnimation ?: SpringAnimation(this, property).also {
        it.spring = context.springForce()
        setTag(key, it)
    }
    spring.animateToFinalPosition(value)
}

fun View.stopSpring(key: Int) = (getTag(key) as? SpringAnimation)?.cancel()
