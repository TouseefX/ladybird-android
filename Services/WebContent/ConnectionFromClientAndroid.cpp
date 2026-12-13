/*
 * Copyright (c) 2026-present, the Ladybird developers.
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

// WebContent's handlers of the messages that the Android port added to WebContentServer.ipc. They're built on every
// platform, as the endpoint has them.

#include <LibWeb/DOM/Document.h>
#include <LibWeb/HTML/Autofill.h>
#include <LibWeb/HTML/HTMLLinkElement.h>
#include <LibWeb/HTML/LocalNavigable.h>
#include <LibWeb/HTML/XMLSerializer.h>
#include <LibWebCommon/Infra/CharacterTypes.h>
#include <WebContent/ConnectionFromClient.h>
#include <WebContent/PageClient.h>

namespace WebContent {

// Whether the link names the page's web app manifest. The manifest keyword is no relationship of the link that LibWeb
// keeps, so it is looked for in the rel attribute.
static bool has_manifest_keyword(Web::HTML::HTMLLinkElement const& link)
{
    auto link_types = link.rel();
    auto view = link_types.utf16_view();
    size_t start = 0;
    for (size_t i = 0; i <= view.length_in_code_units(); ++i) {
        if (i != view.length_in_code_units() && !Web::Infra::is_ascii_whitespace(view.code_unit_at(i)))
            continue;
        if (i > start && view.substring_view(start, i - start).equals_ignoring_ascii_case(u"manifest"sv))
            return true;
        start = i + 1;
    }
    return false;
}

void ConnectionFromClient::get_page_content(Web::PageId page_id, u64 request_id)
{
    GC::Ptr<Web::DOM::Document> document;
    if (auto page = this->page(page_id); page.has_value())
        document = page->page().local_traversable()->active_document();
    if (!document) {
        async_did_get_page_content(page_id, request_id, Optional<URL::URL> {}, Optional<URL::URL> {}, String {}, String {});
        return;
    }

    // https://w3c.github.io/manifest/#using-a-link-element-to-link-to-a-manifest
    // The manifest is the one that the first link element in tree order with the manifest keyword names.
    Optional<URL::URL> manifest_url;
    document->for_each_in_subtree_of_type<Web::HTML::HTMLLinkElement>([&](Web::HTML::HTMLLinkElement& link) {
        if (!has_manifest_keyword(link))
            return Web::TraversalDecision::Continue;
        if (auto href = link.get_attribute(Web::HTML::AttributeNames::href); href.has_value() && !href->is_empty())
            manifest_url = document->encoding_parse_url(href->utf16_view());
        return Web::TraversalDecision::Break;
    });

    // NB: The page as it is now, scripts' changes included, for the browser to show in a simpler form. Pages too large to
    //     send whole are left out.
    static constexpr size_t maximum_html_length = 16 * MiB;
    auto html = document->serialize_fragment(Web::HTML::RequireWellFormed::No);
    String html_utf8;
    if (html.has_value() && html->length_in_code_units() <= maximum_html_length)
        html_utf8 = html->to_utf8();

    async_did_get_page_content(page_id, request_id, document->url(), move(manifest_url), document->title().to_utf8(), move(html_utf8));
}

void ConnectionFromClient::autofill(Web::PageId page_id, Web::HTML::CrossProcessId document_id, Vector<Web::HTML::AutofillValue> values)
{
    auto page = this->page(page_id);
    if (!page.has_value())
        return;
    GC::Ptr<Web::DOM::Document> document;
    for (auto const& navigable : page->page().hosted_navigables()) {
        auto active_document = navigable->active_document();
        if (active_document && active_document->is_fully_active() && active_document->id() == document_id) {
            document = active_document;
            break;
        }
    }
    // NB: The values are for the document they were asked for, not for one that replaced it.
    if (!document)
        return;
    Web::HTML::autofill(*document, values);
    update_input_method_state(page_id);
}

void ConnectionFromClient::update_autofill_form(Web::PageId page_id)
{
    // Only Android asks the UI for the forms that its password managers fill.
#if defined(AK_OS_ANDROID)
    auto page = this->page(page_id);
    if (!page.has_value())
        return;

    Optional<Web::HTML::AutofillForm> form;
    auto navigable = page->page().hosted_focused_navigable();
    if (auto document = navigable ? navigable->active_document() : nullptr) {
        if (auto* element = as_if<Web::DOM::Element>(document->focused_area().ptr()))
            form = Web::HTML::autofill_form_of_focused_element(*element);
    }

    if (page->set_autofill_form(form))
        async_did_update_autofill_form(page_id, move(form));
#else
    (void)page_id;
#endif
}

void ConnectionFromClient::will_hand_off_navigation_to_external_software(Web::PageId page_id, Web::HTML::CrossProcessId navigable_id, Utf16String navigation_id)
{
    auto page = this->page(page_id);
    if (!page.has_value())
        return;
    if (auto* navigable = as_if<Web::HTML::LocalNavigable>(page->page().navigable_with_id(navigable_id).ptr()))
        navigable->will_hand_off_navigation_to_external_software(navigation_id);
}

}
