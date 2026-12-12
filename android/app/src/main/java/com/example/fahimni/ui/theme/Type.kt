package com.example.fahimni.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.sp
import com.example.fahimni.R

// Noto Sans Arabic, SIL Open Font License (see licenses/OFL-NotoSansArabic.txt).
val NotoSansArabic = FontFamily(
    Font(R.font.noto_sans_arabic_regular, FontWeight.Normal),
    Font(R.font.noto_sans_arabic_bold, FontWeight.Bold),
)

// Every style: at least 22sp, line height 1.5x, no italics, no underline, start-aligned.
private fun style(size: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
    fontFamily = NotoSansArabic,
    fontWeight = weight,
    fontStyle = FontStyle.Normal,
    fontSize = size.sp,
    lineHeight = (size * 1.5f).sp,
    letterSpacing = 0.sp,
    textDecoration = TextDecoration.None,
    textAlign = TextAlign.Start,
)

val FahimniTypography = Typography(
    displayLarge = style(44, FontWeight.Bold),
    displayMedium = style(40, FontWeight.Bold),
    displaySmall = style(36, FontWeight.Bold),
    headlineLarge = style(32, FontWeight.Bold),
    headlineMedium = style(30, FontWeight.Bold),
    headlineSmall = style(28, FontWeight.Bold),
    titleLarge = style(28, FontWeight.Bold),
    titleMedium = style(24, FontWeight.Bold),
    titleSmall = style(22, FontWeight.Bold),
    bodyLarge = style(24),
    bodyMedium = style(22),
    bodySmall = style(22),
    labelLarge = style(24, FontWeight.Bold),
    labelMedium = style(22, FontWeight.Bold),
    labelSmall = style(22, FontWeight.Bold),
)
