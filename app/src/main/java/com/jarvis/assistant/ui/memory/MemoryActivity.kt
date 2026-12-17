package com.jarvis.assistant.ui.memory

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.data.memory.MemoryEntity
import com.jarvis.assistant.data.memory.SemanticMemoryIndex
import com.jarvis.assistant.databinding.ActivityMemoryBinding
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale

class MemoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMemoryBinding
    private val memoryRepo by lazy { JarvisApp.instance.memoryRepository }
    private val memoryManager by lazy { JarvisApp.instance.memoryManager }
    private val sessionBridgeManager by lazy { JarvisApp.instance.sessionBridgeManager }
    private lateinit var adapter: MemoryAdapter

    private var allMemories: List<MemoryEntity> = emptyList()
    private var selectedCategory: String = "All"
    private var searchQuery: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMemoryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupToolbar()
        setupRecyclerView()
        setupCategoryChips()
        setupSearch()
        observeMemories()
    }

    private fun setupToolbar() {
        binding.btnBack.setOnClickListener { finish() }
        binding.btnAddMemory.setOnClickListener { showAddMemoryDialog() }
        binding.btnClearBridges.setOnClickListener { confirmClearSessionBridges() }
    }

    private fun setupRecyclerView() {
        adapter = MemoryAdapter(
            onEdit = { memory -> showEditMemoryDialog(memory) },
            onDelete = { memory -> confirmDeleteMemory(memory) }
        )
        binding.rvMemories.layoutManager = LinearLayoutManager(this)
        binding.rvMemories.adapter = adapter
    }

    private fun setupCategoryChips() {
        val chips = listOf(
            Pair(binding.chipCategoryAll, "All"),
            Pair(binding.chipCategorySkills, MemoryEntity.CATEGORY_SKILLS),
            Pair(binding.chipCategoryPersonal, MemoryEntity.CATEGORY_PERSONAL),
            Pair(binding.chipCategoryPreferences, MemoryEntity.CATEGORY_PREFERENCES),
            Pair(binding.chipCategoryContacts, MemoryEntity.CATEGORY_CONTACTS),
            Pair(binding.chipCategoryRoutines, MemoryEntity.CATEGORY_ROUTINES),
            Pair(binding.chipCategoryNotes, MemoryEntity.CATEGORY_NOTES),
            Pair(binding.chipCategorySessionBridge, MemoryEntity.CATEGORY_SESSION_BRIDGE)
        )

        for ((view, category) in chips) {
            view.setOnClickListener {
                selectedCategory = category
                updateChipStyles(chips, view)
                filterAndDisplay()
            }
        }
    }

    private fun updateChipStyles(chips: List<Pair<TextView, String>>, selectedView: TextView) {
        for ((view, _) in chips) {
            if (view == selectedView) {
                view.setBackgroundResource(R.drawable.bg_chip_selected)
                view.setTextColor(ContextCompat.getColor(this, R.color.primary_cyan))
            } else {
                view.setBackgroundResource(R.drawable.bg_chip_unselected)
                view.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }
    }

    private fun setupSearch() {
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                searchQuery = s?.toString()?.trim() ?: ""
                filterAndDisplay()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun observeMemories() {
        lifecycleScope.launch {
            memoryRepo.getAllMemoriesFlow().collectLatest { memories ->
                allMemories = memories
                filterAndDisplay()
            }
        }
    }

    private fun filterAndDisplay() {
        val now = System.currentTimeMillis()
        val filtered = allMemories.filter { mem ->
            if (mem.isExpired(now)) return@filter false
            val matchesCategory = when (selectedCategory) {
                "All" -> mem.category != MemoryEntity.CATEGORY_SESSION_BRIDGE || searchQuery.isNotBlank()
                else -> mem.category.equals(selectedCategory, ignoreCase = true)
            }
            val matchesSearch = if (searchQuery.isBlank()) {
                true
            } else {
                SemanticMemoryIndex.matchesQuery(mem, searchQuery, now)
            }
            matchesCategory && matchesSearch
        }

        binding.btnClearBridges.visibility =
            if (selectedCategory == MemoryEntity.CATEGORY_SESSION_BRIDGE && filtered.isNotEmpty()) View.VISIBLE else View.GONE

        binding.tvMemoryCount.text = when (selectedCategory) {
            MemoryEntity.CATEGORY_SKILLS -> "LEARNED SKILLS & TAUGHT TASKS (${filtered.size})"
            MemoryEntity.CATEGORY_SESSION_BRIDGE -> "SESSION BRIDGES (${filtered.size})"
            else -> "SAVED MEMORIES (${filtered.size})"
        }
        adapter.submitList(filtered)

        if (filtered.isEmpty()) {
            binding.tvNoMemories.visibility = View.VISIBLE
            binding.tvNoMemories.text = when (selectedCategory) {
                MemoryEntity.CATEGORY_SKILLS ->
                    "No learned tasks yet. Say 'Jarvis, main tumhe sikhata hoon' to teach any task by Voice + Touch!"
                MemoryEntity.CATEGORY_SESSION_BRIDGE ->
                    "No Session Bridges saved yet. Continuity snapshots are created automatically between sessions."
                else -> getString(R.string.no_memories)
            }
        } else {
            binding.tvNoMemories.visibility = View.GONE
        }
    }

    private fun confirmClearSessionBridges() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Clear Session Bridges")
            .setMessage("Remove all cross-session bridge summaries? Permanent facts, routines, and rules remain untouched.")
            .setPositiveButton("CLEAR BRIDGES") { _, _ ->
                lifecycleScope.launch {
                    val count = sessionBridgeManager.clearSessionBridges()
                    Toast.makeText(this@MemoryActivity, "Cleared $count Session Bridge(s)", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun showAddMemoryDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 16)
        }

        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MemoryActivity,
                android.R.layout.simple_spinner_dropdown_item,
                MemoryEntity.ALL_CATEGORIES
            )
            val preselectIdx = MemoryEntity.ALL_CATEGORIES.indexOf(selectedCategory)
            if (preselectIdx >= 0) {
                setSelection(preselectIdx)
            }
            setBackgroundResource(R.drawable.bg_input_field)
            setPadding(16, 16, 16, 16)
        }

        val editText = EditText(this).apply {
            hint = if (selectedCategory == MemoryEntity.CATEGORY_SKILLS) {
                "e.g., Task: Share Reel -> 1. Tap Share 2. Tap Add to story"
            } else {
                "e.g., My favorite song is Believer"
            }
            setTextColor(ContextCompat.getColor(this@MemoryActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@MemoryActivity, R.color.text_muted))
            setBackgroundResource(R.drawable.bg_input_field)
            setPadding(24, 24, 24, 24)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 24 }
        }

        layout.addView(spinner)
        layout.addView(editText)

        MaterialAlertDialogBuilder(this)
            .setTitle(if (selectedCategory == MemoryEntity.CATEGORY_SKILLS) "Add Learned Skill" else "Add New Memory")
            .setView(layout)
            .setPositiveButton("SAVE") { _, _ ->
                val fact = editText.text.toString().trim()
                val category = spinner.selectedItem.toString()
                if (fact.isNotBlank()) {
                    lifecycleScope.launch {
                        if (category == MemoryEntity.CATEGORY_SKILLS) {
                            memoryRepo.saveMemory(
                                rawText = fact,
                                category = MemoryEntity.CATEGORY_SKILLS,
                                key = "skill_${fact.take(25).lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_")}",
                                value = fact,
                                temporalType = MemoryEntity.TEMPORAL_RECURRING,
                                resolvedTime = "Learned Skill (Manual)"
                            )
                        } else {
                            JarvisApp.instance.memoryManager.processExtractedFact(
                                fact = fact,
                                topic = category
                            )
                        }
                        Toast.makeText(this@MemoryActivity, "Saved to $category", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun showEditMemoryDialog(memory: MemoryEntity) {
        val editText = EditText(this).apply {
            setText(memory.rawText)
            setTextColor(ContextCompat.getColor(this@MemoryActivity, R.color.text_primary))
            setBackgroundResource(R.drawable.bg_input_field)
            setPadding(24, 24, 24, 24)
        }

        val container = LinearLayout(this).apply {
            setPadding(48, 24, 48, 16)
            addView(editText)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Edit Memory")
            .setView(container)
            .setPositiveButton("UPDATE") { _, _ ->
                val newFact = editText.text.toString().trim()
                if (newFact.isNotBlank()) {
                    lifecycleScope.launch {
                        memoryManager.editMemoryEntity(memory, newFact)
                        Toast.makeText(this@MemoryActivity, "Memory updated", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun confirmDeleteMemory(memory: MemoryEntity) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete Memory")
            .setMessage("Are you sure you want JARVIS to forget this fact?\n\n\"${memory.rawText}\"")
            .setPositiveButton("DELETE") { _, _ ->
                lifecycleScope.launch {
                    memoryManager.deleteMemoryByIdSynced(memory.id)
                    Toast.makeText(this@MemoryActivity, "Memory deleted", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }
}
