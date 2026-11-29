package com.aggregatorx.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aggregatorx.app.data.model.*
import com.aggregatorx.app.data.repository.AggregatorRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import javax.inject.Inject

@HiltViewModel
class ProvidersViewModel @Inject constructor(
    private val repository: AggregatorRepository
) : ViewModel() {
    
    private val _uiState = MutableStateFlow(ProvidersUiState())
    val uiState: StateFlow<ProvidersUiState> = _uiState.asStateFlow()
    
    val providers: StateFlow<List<Provider>> = repository.getAllProviders()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    
    private val _analyzingProviders = MutableStateFlow<Set<String>>(emptySet())
    val analyzingProviders: StateFlow<Set<String>> = _analyzingProviders.asStateFlow()

    private val _deepAnalyzingProviders = MutableStateFlow<Set<String>>(emptySet())
    val deepAnalyzingProviders: StateFlow<Set<String>> = _deepAnalyzingProviders.asStateFlow()
    
    fun toggleProvider(providerId: String, enabled: Boolean) {
        viewModelScope.launch {
            repository.setProviderEnabled(providerId, enabled)
        }
    }
    
    fun analyzeProvider(providerId: String) {
        viewModelScope.launch {
            _analyzingProviders.update { it + providerId }
            
            try {
                val analysis = repository.analyzeProvider(providerId)
                _uiState.update { 
                    it.copy(
                        lastAnalysis = analysis,
                        message = "Analysis completed successfully"
                    ) 
                }
            } catch (e: Exception) {
                _uiState.update { 
                    it.copy(error = e.message ?: "Analysis failed") 
                }
            } finally {
                _analyzingProviders.update { it - providerId }
            }
        }
    }
    
    /**
     * Deep AI schema pass: rendered HTML → OpenRouter → verify against the
     * saved schema → replace only when the AI schema scores better.
     */
    fun deepAnalyzeProvider(providerId: String) {
        viewModelScope.launch {
            _deepAnalyzingProviders.update { it + providerId }
            try {
                val report = withTimeout(180_000L) {
                    repository.deepReanalyzeProvider(providerId)
                }
                val message = if (report.improved)
                    "AI schema upgraded (score \${report.previousScore.toInt()} → \${report.newScore.toInt()})"
                else
                    "Saved schema kept as best (AI score \${report.newScore.toInt()} vs \${report.previousScore.toInt()})"
                _uiState.update { it.copy(lastAnalysis = report.analysis, message = message) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(error = e.message ?: "AI deep analysis failed") }
            } finally {
                _deepAnalyzingProviders.update { it - providerId }
            }
        }
    }

    fun deleteProvider(providerId: String) {
        viewModelScope.launch {
            try {
                repository.deleteProvider(providerId)
                _uiState.update { it.copy(message = "Provider deleted") }
            } catch (e: Exception) {
                _uiState.update { it.copy(error = e.message ?: "Delete failed") }
            }
        }
    }
    
    fun clearMessage() {
        _uiState.update { it.copy(message = null) }
    }
    
    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }
}

data class ProvidersUiState(
    val lastAnalysis: SiteAnalysis? = null,
    val message: String? = null,
    val error: String? = null
)
