package com.example.fees.domain

interface FeePolicy {
    val id: String
    val version: Int
    fun supports(transaction: Transaction): Boolean
    fun calculate(transaction: Transaction): FeeCalculation
}
