package com.campusbrain.app.ui.ask

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.transition.MaterialFadeThrough
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.campusbrain.app.R
import com.campusbrain.app.data.AnswerResult
import com.campusbrain.app.data.BrainRepository
import com.campusbrain.app.data.InitState
import com.campusbrain.app.data.auth.Licensing
import com.campusbrain.app.databinding.FragmentAskBinding
import com.campusbrain.app.pack.OrgPack
import com.campusbrain.app.pack.PackChoice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The router-driven surface: a question in, a routed and cited answer out.
 *
 * Every answer shows which of the four routes handled it and can expand the
 * decision trace. The point of the system is that it classifies before it
 * answers; a bubble that only showed prose would hide the part worth seeing.
 */
class AskFragment : Fragment() {
    // Sibling tabs are peers, so they cross-fade rather than slide: a
    // directional transition would imply a hierarchy the bottom bar does not
    // have. MaterialFadeThrough carries Material's own easing and duration,
    // which is why it is used instead of a hand-rolled alpha animation.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enterTransition = MaterialFadeThrough()
        exitTransition = MaterialFadeThrough()
    }


    private var _binding: FragmentAskBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: MessageAdapter

    /** The organization on screen, or null before the first one is drawn. */
    private var shown: OrgPack? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentAskBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        adapter = MessageAdapter(ownWords = { shown?.ui?.say(it) ?: it }) { docId ->
            findNavController().navigate(
                R.id.docDetailFragment, Bundle().apply { putString("docId", docId) })
        }
        binding.messages.layoutManager = LinearLayoutManager(requireContext())
        binding.messages.adapter = adapter

        showOrganization(PackChoice.current(requireContext()))
        binding.orgSwitch.setOnClickListener { chooseOrganization() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                BrainRepository.state.collect { s ->
                    if (s is InitState.Ready) showOrganization(s.repo.pack)
                }
            }
        }

        binding.input.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                // Blank input is disabled at the button, not just guarded in the
                // router: it is the one query that could print the roster.
                binding.send.isEnabled = !s.isNullOrBlank()
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })

        binding.send.setOnClickListener { submit(binding.input.text?.toString().orEmpty()) }
        binding.input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submit(binding.input.text?.toString().orEmpty()); true
            } else false
        }
    }

    /**
     * Puts one organization on screen: its name, its opening line and its
     * suggested questions. A change of organization clears the conversation,
     * because an answer about one of them must never sit under the other's
     * name.
     */
    private fun showOrganization(pack: OrgPack) {
        if (shown?.id == pack.id) return
        if (shown != null) {
            adapter.clear()
            binding.emptyHint.visibility = View.VISIBLE
        }
        shown = pack
        binding.orgSwitch.text = getString(R.string.org_switch_fmt, pack.name)
        binding.orgSwitch.visibility = if (OrgPack.all.size > 1) View.VISIBLE else View.GONE
        binding.emptyTitle.text = pack.ui.askTitle ?: getString(R.string.ask_empty_title)
        binding.input.hint = pack.ui.inputHint ?: getString(R.string.ask_hint)
        binding.emptyBody.text = pack.ui.askHint ?: getString(R.string.ask_empty_hint)

        // Cleared first: a second pass over a populated row would stack five
        // more chips behind the first five.
        binding.chipRow.removeAllViews()
        pack.ui.suggestions.forEach { s ->
            val chip = layoutInflater.inflate(R.layout.item_suggestion, binding.chipRow, false)
            (chip as android.widget.TextView).text = s.label
            // The label is what fits on a chip; the question is what gets
            // asked. A screen reader should hear the second, because "Minimum
            // attendance" does not tell anyone what pressing it will do.
            chip.contentDescription = s.question
            chip.setOnClickListener { submit(s.question) }
            binding.chipRow.addView(chip)
        }
    }

    private fun chooseOrganization() {
        val packs = OrgPack.all
        val now = packs.indexOfFirst { it.id == shown?.id }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.org_switch_title)
            .setSingleChoiceItems(packs.map { it.name }.toTypedArray(), now) { dialog, which ->
                dialog.dismiss()
                if (which != now) switchTo(packs[which])
            }
            .setNegativeButton(R.string.org_switch_cancel, null)
            .show()
    }

    private fun switchTo(pack: OrgPack) {
        val context = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            // The screen follows BrainRepository.state, so it changes when the
            // corpus has, and not before.
            val ok = withContext(Dispatchers.IO) { BrainRepository.switchTo(context, pack) }
            if (!ok) Toast.makeText(context, R.string.org_switch_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun submit(query: String) {
        if (query.isBlank()) return
        binding.input.setText("")
        binding.emptyHint.visibility = View.GONE
        adapter.addUser(query)
        // Retrieval, embedding and composition take one to three seconds on
        // the phone. Until now the screen showed the question and then
        // nothing, which on a device with no network activity to point at
        // looks exactly like an app that has hung.
        adapter.showPending(getString(R.string.ask_working))
        scrollToEnd()

        viewLifecycleOwner.lifecycleScope.launch {
            val ready = BrainRepository.state.value as? InitState.Ready
            val result: AnswerResult? = ready?.let {
                withContext(Dispatchers.IO) { runCatching { it.repo.router.answer(query) }.getOrNull() }
            }
            // Asked of one organization, finished after a switch to another:
            // the conversation it belongs to is gone.
            if (ready != null && ready.repo.pack.id != shown?.id) return@launch
            adapter.clearPending()
            when {
                // Two different failures that used to share one sentence. The
                // corpus being absent is an install problem the student can
                // act on; a query that threw is not.
                ready == null -> adapter.addError(
                    getString(R.string.error_no_corpus_title),
                    getString(R.string.error_no_corpus_body),
                )
                result == null -> adapter.addError(
                    getString(R.string.error_answer_title),
                    getString(R.string.error_answer_body),
                )
                else -> {
                    adapter.addAnswer(result)
                    // The instrumentation point, and it is HERE rather than in
                    // QueryRouter.answer() -- which is the real chokepoint --
                    // for two reasons.
                    //
                    // The structural one: this is a counter increment on an
                    // in-memory object, written down only at onStop. Putting
                    // it at the chokepoint would put it inside the answer path,
                    // and the obvious implementation there is a row per query
                    // in user_corpus.db, which is a third writer on a file an
                    // import already holds an EXCLUSIVE lock on for fifty
                    // embeddings at a time. See QueryLog's header.
                    //
                    // The narrow one: retrieval/ belongs to someone else, and
                    // an analytics feature is not a reason to reach into it.
                    //
                    // Note what is recorded: a route, a boolean, and the doc
                    // ids the answer cited. Not the question. QueryLog.record
                    // has no parameter that could carry one.
                    Licensing.queryLog.record(
                        route = result.route,
                        abstained = result.abstained,
                        citedDocIds = result.sources.map { it.docId },
                    )
                    // The opt-in door, and inert unless an admin turned the
                    // local sample on. Called unconditionally on purpose: the
                    // check belongs in one place, inside QueryLog, rather than
                    // being repeated at every call site where it can be got
                    // wrong once and be wrong forever.
                    Licensing.queryLog.recordText(query)
                }
            }
            scrollToEnd()
        }
    }

    private fun scrollToEnd() {
        binding.messages.post { binding.messages.scrollToPosition(adapter.itemCount - 1) }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
        shown = null
    }
}
