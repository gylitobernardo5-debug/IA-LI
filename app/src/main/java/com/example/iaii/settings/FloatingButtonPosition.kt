package com.example.iaii.settings

/**
 * Posições fixas e configuráveis do botão flutuante estático.
 * Durante a utilização normal o botão nunca pode ser arrastado.
 */
enum class FloatingButtonPosition(val labelPt: String) {
    TOP_RIGHT("Superior direita"),
    MIDDLE_RIGHT("Meio direita"),
    BOTTOM_RIGHT("Inferior direita"),
    TOP_LEFT("Superior esquerda"),
    MIDDLE_LEFT("Meio esquerda"),
    BOTTOM_LEFT("Inferior esquerda")
}
