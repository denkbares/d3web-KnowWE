/*
 * Copyright (C) 2014 denkbares GmbH, Germany
 *
 * This is free software; you can redistribute it and/or modify it under the
 * terms of the GNU Lesser General Public License as published by the Free
 * Software Foundation; either version 3 of the License, or (at your option) any
 * later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this software; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA, or see the FSF
 * site: http://www.fsf.org.
 */

KNOWWE = typeof KNOWWE === "undefined" ? {} : KNOWWE;
KNOWWE.core = KNOWWE.core || {};
KNOWWE.core.plugin = KNOWWE.core.plugin || {};

KNOWWE.core.plugin.objectinfo = function() {

  return {

    /**
     * shows a list of similar terms
     */
    lookUp: function(element) {
      if (!element) element = document;
      element = jq$(element);
      const terms = element.find(".objectinfo-terms");
      if (!terms.exists()) return;
      const response = terms.first().text();
      const termsJson = JSON.parse(response);
      const a = termsJson.allTerms;
      element.find(".objectinfo-search").autocomplete({
        source: a
      });
      element.find(".objectinfo-search").on(
        "autocompleteselect",
        function(event, ui) {
          KNOWWE.plugin.compositeEditTool.openCompositeEditDialog(ui.item.value);
        });

      //Open "Show Info" on Enter key press only if term exists - otherwise do nothing
      element.find(".objectinfo-search").keyup(function(e) {
        if (e.keyCode === 13) {
          const val = jq$(".objectinfo-search").val();
          if (jq$.inArray(val, a) !== -1) {
            KNOWWE.plugin.compositeEditTool.openCompositeEditDialog(val);
          }

        }
      });
    }
  };
}();

/**
 * Handle anchors
 * @type {{init: KNOWWE.plugin.anchor.init}}
 */
KNOWWE.plugin.anchor = function() {
  function getAnchor() {
    if (window.location.hash) {
      return window.location.hash.substring(1);
    }
    const urlParams = new URLSearchParams(window.location.search);
    return urlParams.get("anchor");
  }

  function getFloatingTableHeaderHeight($element) {
    let $tableHeader = $element.parents("table.sticky-header").find("thead");
    if ($tableHeader.exists()) {
      return $tableHeader.height();
    } else {
      return 0;
    }
  }

  function scrollIntoView($element) {
    let headerHeight = jq$(".navigation").height();
    let elementOffset = $element.offset().top;
    if (elementOffset === 0) { // some anchors seem to not have an offset or are display: none...
      elementOffset = $element.parent().offset().top;
    }
    if (elementOffset === 0) return; // nothing to do
    let scrollTop = elementOffset
      // header will be fixed to the top, so we have to scroll a bit further
      - headerHeight
      // 10 additional margin
      - 10
      // if the hash anchor is inside a table, scroll additional 100px to also account for fixed table header
      - getFloatingTableHeaderHeight($element);
    jq$("html, body").animate({
      scrollTop: scrollTop
    }, 1); // somehow 0 does not work, 1 does...
  }


  return {

    init: function() {
      let name = getAnchor();
      if (!name) return;

      jq$(".anchor-highlight").removeClass("highlight").removeClass("anchor-highlight");
      const sectionId = name.substr(name.lastIndexOf("-") + 1).toLowerCase();
      // first, try to find section directly
      let section = jq$("[sectionid=\"" + sectionId + "\"]");
      if (section.exists()) {
        section.addClass("highlight");
        section.addClass("anchor-highlight");
        scrollIntoView(section);
        return;
      }

      // section not found, try highlighting from anchor to anchor-end
      const anchor = jq$(".anchor[name=\"" + name + "\"]");
      if (anchor.exists()) {
        scrollIntoView(anchor.parent());
        const endSelector = ".anchor,.anchor-end[name=\"" + name + "\"]";
        if (!anchor.nextAll(endSelector).exists()) return;
        let next = anchor.next();
        while (!next.is(endSelector)) {
          next.addClass("highlight");
          next.addClass("anchor-highlight");
          next = next.next();
        }
      }

      section = jq$("#" + sectionId);
      if (section.exists()) {
        scrollIntoView(section);
        return;
      }

      section = jq$("#" + name); // ordinary JSPWiki hash anchor links
      if (!section.exists()) {
        section = jq$("[id=\"" + name + "\"]"); // ordinary JSPWiki hash anchor links, if it contains + char
      }
      if (section.exists()) {
        setTimeout(function() { // deferred, so normal hash anchor scroll has already happened
          scrollIntoView(section);
        }, 0);
        return;
      }
    }
  };
}();

KNOWWE.plugin.renaming = function() {

  const sectionsCache = {};

  const otherOccurencesHashMap = {};

  let viewRoot = {};

  /**
   * Renames all occurrences of a specific term.
   */
  function renameTerms(options) {
    let forceRename = options.forceRename || false;
    let termName = options.termName;
    let termReplacement = options.termReplacement;
    let sectionId = options.sectionId;
    if (termName && (termReplacement || termReplacement === "")) {

      const changeNote = "Renaming: \"" + termName + "\" -> \"" + termReplacement + "\"";
      const params = {
        action: options.action,
        termName: termName,
        termReplacement: termReplacement,
        sectionId: sectionId,
        changeNote: changeNote,
        force: forceRename
      };

      KNOWWE.core.util.updateProcessingState(1);

      jq$.ajax({
        type: "post", url: KNOWWE.core.util.getURL(params),

        success: function(jsonResponse, text, request) {
          if (jsonResponse.same) {
            alert("The term has not changed (renaming is case-insensitive).");
            KNOWWE.core.util.reloadPage(request);
          } else {
            if (jsonResponse.alreadyExists) {
              if (jsonResponse.noForce) {
                alert("A term with this name already exists!");
                KNOWWE.core.util.reloadPage(request);
              } else if (confirm("A term with this name already exists, are you sure you want to merge both terms?")) {
                options.forceRename = true;
                renameTerms(options);
              } else {
                KNOWWE.core.util.reloadPage(request);
              }
            } else {
              KNOWWE.helper.observer.notify("renamed");
              KNOWWE.core.util.reloadPage(request);
            }
            if (jsonResponse.missingEditRights) {
              if (jsonResponse.noForce) {
                alert("You are not allowed to rename all occurrences of this term (e.g. because it is used in an attached article).");
                KNOWWE.core.util.reloadPage(request);
              } else if (confirm("You are not allowed to rename all occurrences of this term (e.g. because it is used in an attached article). \nDo you want to rename all possible ones? WARNING: This will may cause failures in the wiki.\nThe terms used in these articles can not be renamed: " + jsonResponse.articles)) {
                options.forceRename = true;
                renameTerms(options);
              } else {
                KNOWWE.core.util.reloadPage(request);
              }
            }
            if (jsonResponse.alreadyExistsMissingEditRights) {
              if (jsonResponse.noForce) {
                alert("A term with this name already exists and you are not allowed to rename all occurrences of this term (e.g. because it is used in an attached article)");
                KNOWWE.core.util.reloadPage(request);
              } else if (confirm("A term with this name already exists and you are not allowed to rename all occurrences of this term (e.g. because it is used in an attached article). Are you sure you want to merge both terms and rename all possible ones? WARNING: This will may cause failures in the wiki.?\nThe terms used in these articles can not be renamed: " + jsonResponse.articles)) {
                options.forceRename = true;
                renameTerms(options);
              } else {
                KNOWWE.core.util.reloadPage(request);
              }
            }
          }
        },

        error: function(request, status, error) {
          KNOWWE.core.util.updateProcessingState(-1);
          console.log(status, error);
          KNOWWE.core.util.reloadPage();
        }
      });
      //KNOWWE.core.util.updateProcessingState(1);
    }

  }

  function getRenamingInfo(sectionId, actionName, callback) {
    const params = {
      action: actionName,
      SectionID: sectionId
    };
    const options = {
      url: KNOWWE.core.util.getURL(params),
      response: {
        action: "none",
        fn: function() {
          const jsonResponse = JSON.parse(this.responseText);
          callback(jsonResponse);
        },
        onError: function() {
          KNOWWE.core.util.updateProcessingState(-1);
        }
      }
    };
    new _KA(options).send();
    KNOWWE.core.util.updateProcessingState(1);
  }

  function restoreOriginal(original) {
    jq$(original).removeClass("click");
    jq$(original).unbind();
    jq$(original).css("min-width", "");
    jq$(original).css("padding-right", "");
    jq$(original).css("width", "");
  }

  function cancelEdit(settings, original) {
    restoreOriginal(original);

    for (let occurence in otherOccurencesHashMap) {
      if (!otherOccurencesHashMap.hasOwnProperty(occurence)) continue;
      const section = sectionsCache[occurence];
      const parent = jq$(otherOccurencesHashMap[occurence]).parent();
      jq$(otherOccurencesHashMap[occurence]).parent().html(section);
      _TM.decorateToolMenus(parent);
    }

  }

  function afterCancelEdit(setting, original) {
    KNOWWE.tooltips.enrich(original);
    _TM.decorateToolMenus(jq$(original));
  }

  function showCurrentEditOnOtherOccurences(text) {
    for (let occurence in otherOccurencesHashMap) {
      if (!otherOccurencesHashMap.hasOwnProperty(occurence)) continue;
      jq$(otherOccurencesHashMap[occurence]).first().text(text);
    }
  }

  function saveOriginalsAndPrepareForEdit(lastPathElement) {
    for (let occurence in otherOccurencesHashMap) {
      if (!otherOccurencesHashMap.hasOwnProperty(occurence)) continue;
      sectionsCache[occurence] = jq$(otherOccurencesHashMap[occurence]).parent().html();
      jq$(otherOccurencesHashMap[occurence]).attr("sectionOccurenceId", occurence);
      jq$(otherOccurencesHashMap[occurence]).empty();
      jq$(otherOccurencesHashMap[occurence]).css("background-color", "var(--highlight-color-light");
      jq$(otherOccurencesHashMap[occurence]).text(lastPathElement);
    }
    KNOWWE.core.util.updateProcessingState(-1);
  }

  function setViewRoot() {

    if (jq$("#compositeEdit").length > 0) {
      viewRoot = "#compositeEdit ";
    } else if (jq$("#pagecontent").length > 0) {
      viewRoot = "#pagecontent ";
    } else {
      viewRoot = ".page-content "; // haddock template
    }

  }

  function initializeOtherOccurencesHashMap(sectionIds) {
    for (let i = 0; i < sectionIds.length; i++) {
      const sectionId = sectionIds[i];
      const toolMenuIdentifier = jq$(viewRoot + ".defaultMarkupFrame span[toolmenuidentifier=" + sectionId + "]");
      if (toolMenuIdentifier.length > 0) {
        otherOccurencesHashMap[sectionId] = toolMenuIdentifier[0].parentNode;
      }
    }
  }

  // noinspection JSUnusedGlobalSymbols
  return {
    renameTerm: function(sectionId, opts) {
      setViewRoot();
      let options = opts || {};
      let infoActionName = options.infoActionName || "GetRenamingInfoAction";
      let renamingActionName = options.renamingActionName || "TermRenamingAction";

      getRenamingInfo(sectionId, infoActionName, function(jsonResponse) {

        const clickedTerm = jq$(viewRoot + "[toolmenuidentifier=" + sectionId + "]").first().parent();
        clickedTerm.addClass("tool-menu-click");

        jq$(".tool-menu-click").editable(function(value) {
          renameTerms({
            sectionId: sectionId,
            termName: jsonResponse.termIdentifier,
            termReplacement: value,
            action: renamingActionName,
            forceRename: false
          });
          return value;
        }, {
          style: "inherit",
          height: "20px",
          onreset: cancelEdit,
          afterreset: afterCancelEdit,
          select: true
        });

        jq$(".tool-menu-click").trigger("click");
        // replace edit field value with sectionText for encoding reasons
        clickedTerm.find("input").val(jsonResponse.lastPathElement).select().autoGrowRenameField(5);

        initializeOtherOccurencesHashMap(jsonResponse.sectionIds);
        saveOriginalsAndPrepareForEdit(jsonResponse.lastPathElement);
        jq$(".tool-menu-click input").keyup(function() {
          showCurrentEditOnOtherOccurences(jq$(this).val());
        });
      });

    }

  };

}();

KNOWWE.core.plugin.renderKDOM = function() {

  jq$(".table_text").hover(function() {
      const that = this;
      setTimeout(function() {
        jq$(that).css("height", that.scrollHeight);
      }, 0);
      // alert(this.scrollHeight);
    }, function() {
      jq$(this).css("height", "18px");
    }
  );
};

KNOWWE.core.plugin.setMarkupSectionActivationStatus = function(id, status) {
  const params = {
    action: "SetMarkupActivationStatus",
    SectionID: id,
    status: status
  };
  const options = {
    url: KNOWWE.core.util.getURL(params),
    response: {
      action: "none",
      fn: function() {
        window.location.reload();
      },
      onError: _EC.onErrorBehavior
    }
  };
  _KU.showProcessingIndicator();
  new _KA(options).send();
};

KNOWWE.plugin.listFilter = function() {

  return {
    initAutoCompletion: function() {
      jq$(".filter-list-section-input").each(function() {
        new TextArea(this);
        new AutoComplete(this, function(callback, prefix) {
          AutoComplete.sendCompletionAction(callback, prefix, "$tsm");
        });
      });
    }
  };
}();

KNOWWE.plugin.listSection = function() {

  // key of the free text filter in the local section storage, has to match GroupedFilterListSectionsRenderer
  const STORAGE_KEY_FILTER = "listFilter";
  // the filter was kept in one cookie per list before, which were never removed and piled up until the request
  // headers got too large for the server (HTTP 431), so these cookies are migrated and removed
  const LEGACY_COOKIE_PREFIX = "list-section.identifier.";

  function getRerenderTarget(element) {
    return element.parent()
      .next(".ReRenderSectionMarker")
      .children(".knowwe-paginationWrapper, .list-section-wrapper")
      .first();
  }

  function getSectionId(element) {
    const listWrapper = getRerenderTarget(element);
    return listWrapper.attr("sectionid") || listWrapper.attr("id");
  }

  function getFilter(sectionId) {
    return KNOWWE.helper.getLocalSectionStorage(sectionId)[STORAGE_KEY_FILTER] || "";
  }

  function setFilter(sectionId, value) {
    if (value) {
      KNOWWE.helper.setToLocalSectionStorage(sectionId, STORAGE_KEY_FILTER, value);
    } else {
      KNOWWE.helper.deleteFromLocalSectionStorage(sectionId, STORAGE_KEY_FILTER);
    }
  }

  function setFilterAndRerender(value, element) {
    const listWrapper = getRerenderTarget(element);
    const sectionId = getSectionId(element);
    setFilter(sectionId, value);
    if (listWrapper.is(".knowwe-paginationWrapper")) {
      KNOWWE.core.plugin.pagination.resetStartRow(sectionId);
    }
    listWrapper.rerender({callback: highlight});
  }

  function migrateLegacyCookies() {
    const cookies = jq$.cookie();
    for (const name in cookies) {
      if (!name.startsWith(LEGACY_COOKIE_PREFIX)) continue;
      // the cookies were written without explicit path, so they usually live in the wiki's directory
      jq$.removeCookie(name);
      jq$.removeCookie(name, {path: "/"});
      const sectionId = name.substring(LEGACY_COOKIE_PREFIX.length);
      const value = (cookies[name] || "").trim();
      // only keep the filters of the lists on this page, the ids of all others are outdated anyway
      const onPage = jq$(".list-section-wrapper").filter((i, e) => jq$(e).attr("sectionid") === sectionId).exists();
      if (value && onPage && !getFilter(sectionId)) setFilter(sectionId, value);
    }
  }

  function highlight($wrapper, previous) {
    let className = "highlighted";
    let $current = $wrapper.find(".list-sections tr.highlighted");
    if (!$current.exists()) {
      $wrapper.find(".list-sections tr:has(th)").addClass(className);
    } else {
      $current.removeClass(className);
      if (previous) {
        $current.prev().addClass(className);
      } else {
        $current.next().addClass(className);
      }
    }
    // $current[0].scrollIntoView({
    //   behavior: "smooth",
    //   block: "start"
    // });
  }

  return {
    initListSectionFilter: function() {

      migrateLegacyCookies();

      let $input = jq$("input.filter-list-section-input");
      if (!$input.exists()) return;

      highlight(jq$(".list-section-wrapper"));

      // restore last value (browser history sometimes forgets)
      $input.each(function() {
        let $this = jq$(this);
        // the filter the server rendered the list with (value attribute, see GroupedFilterListSectionsRenderer)
        const renderedFilter = ($this.attr("value") || "").trim();
        const storedFilter = getFilter(getSectionId($this));
        $this.val(storedFilter);
        // only rerender if the page was rendered with another filter than the one of the local section storage,
        // e.g. because the server's copy of the storage got lost with the http session; rendering large lists
        // takes some seconds, so we do not want to render them twice on each page load
        if (storedFilter.trim() !== renderedFilter) {
          getRerenderTarget($this).rerender({callback: highlight});
        }
      });

      // focus and highlight first input on page
      $input.first().focus().selectRange(0, $input.val().length);
      $input.on("change paste keyup", function(event) {
        let $wrapper = jq$(this).parents(".grouped-list-section-wrapper");
        if (event.keyCode === 13) { // ENTER
          $wrapper.find(".list-sections .highlighted .list-sections-name a")[0].click();
          return;
        } else if (event.keyCode === 40) { // ARROW DOWN
          highlight($wrapper);
        } else if (event.keyCode === 38) { // ARROW UP
          highlight($wrapper, true);
        }
        let inputField = jq$(this);
        const inputText = inputField.val();
        if (inputText === getFilter(getSectionId(inputField))) return;
        setFilterAndRerender(inputText, inputField);
      });

      // init 'clear' button; scoped to the text filter, the pagination column filters use the same class
      jq$(".grouped-list-section-wrapper .filter-input .clear-filter").on("click", function() {
        let $input = jq$(this).parents(".grouped-list-section-wrapper").find("input.filter-list-section-input");
        $input.val("");
        $input.trigger("change");
      });
    },

    highlight: function($wrapper) {
      highlight($wrapper);
    }
  };
}();

KNOWWE.tooltips = {};

KNOWWE.tooltips.enrich = function(element) {
  // first, we filter nested tooltiped objects
  // (e.g. a span with title contains another span with title)
  // this way, tooltipser behaves with nested tooltips the same way
  // normal tooltips behave: The most inner tooltips is shown exclusively
  if (element) {
    element = jq$(element);
  } else {
    element = jq$(document);
  }
  element.find(".tooltipster").each(function() {
    const anscestor = jq$(this).parents(".tooltipster");
    if (anscestor.exists()) {
      anscestor.removeAttr("title");
      anscestor.removeClass("tooltipster");
    }
  });
  element.find(".tooltipster").each(function() {
    let $this = jq$(this);
    let delay = $this.attr("delay") || 1300;
    let trigger = $this.attr("trigger") || "hover";
    $this.tooltipster({
      position: "top-left",
      edgeMargin: 15,
      interactive: true,
      multiple: true,
      delay: delay,
      contentAsHTML: true,
      updateAnimation: false,
      trigger: trigger,
      theme: ".tooltipster-knowwe",
      functionBefore: function(origin, continueTooltip) {
        // check if dom has changed since triggering... if source no longer exists, don't show tool tip
        if (!document.contains(origin[0])) {
          return;
        }
        // check if we have an ajax-tooltip
        // and only do once for each tooltip
        const src = origin.data("tooltip-src");
        if (!src) {
          continueTooltip();
          return;
        }
        origin.data("tooltip-src", null);
        // show ajax-spinner until request is arriving
        origin.tooltipster("update", "<span class=\"ajaxLoader\">loading tooltip...</span>");
        continueTooltip();
        // request new content
        jq$.ajax(src, {
          success: function(json) {
            let html = json;
            if (_EC.isBlank(html)) {
              html = "No tooltip available";
            }
            if (jq$.isPlainObject(json)) {
              html = json.html;
            } else {
              try {
                const obj = JSON.parse(json);
                if (jq$.isArray(obj)) html = obj[0];
                else if (obj.html) {
                  html = obj.html;
                }
              } catch (ignore) {
                console.log("Invalid JSON when fetching tooltip: " + json);
              }
            }
            origin.tooltipster("update", html).tooltipster("reposition");
          },
          error: function(request, status, error) {
            KNOWWE.notification.error(error, "Cannot get tooltip content", src);
            origin.tooltipster("hide");
          }
        });
      }
    });
  });
};

/**
 * Closes the drop-downs of expandable tools in section lists (see ListSectionsRenderer#expandableTools) like a menu:
 * when clicking outside (or on one of its tools), when pressing escape, and when scrolling, as the drop-down does not
 * move along with a horizontally scrolled table. The listeners are installed once on the document, so they also cover
 * the lists of rerendered sections.
 */
(function() {
  const selector = "details.list-sections-expandable-tools";

  function close(except) {
    document.querySelectorAll(selector + "[open]").forEach(function(details) {
      if (details !== except) details.open = false;
    });
  }

  document.addEventListener("click", function(event) {
    const details = event.target.closest ? event.target.closest(selector) : null;
    // a click on the summary toggles its own drop-down (natively), a click on a tool closes it after the tool's action
    const onSummary = details && event.target.closest("summary") && event.target.closest("summary").parentElement === details;
    close(onSummary ? details : null);
  });

  document.addEventListener("keydown", function(event) {
    if (event.key === "Escape") close(null);
  });

  // scroll events do not bubble, so capture them to also get the ones of scrolling boxes (e.g. the list itself);
  // synthetic ones (e.g. dispatched to update sticky headers) are ignored
  document.addEventListener("scroll", function(event) {
    if (event.isTrusted) close(null);
  }, {capture: true, passive: true});
})();

KNOWWE.kdomtreetable = {};

KNOWWE.kdomtreetable.init = function() {
  jq$(".renderKDOMTable").each(function() {
    jq$(this).agikiTreeTable({
      expandable: true,
      clickableNodeNames: true,
      persist: true,
      article: jq$(this).closest(".defaultMarkupFrame").attr("id")
    });
  });
  KNOWWE.kdomtreetable.setOverflow();
};

KNOWWE.kdomtreetable.setOverflow = function() {
  jq$(".table_text").hover(function() {
    const elem = jq$(this);
    elem.data("stillin", "yes");
    setTimeout(function() {
      if (elem.data("stillin") === "yes") {
        elem.css("overflow", "auto");
      }
    }, 700);
  }, function() {
    jq$(this).data("stillin", "no");
    jq$(this).css("overflow", "hidden");
  });
};

KNOWWE.kdomtreetable.revealRenderKDOMTable = function(id) {
  const treetable = jq$(".renderKDOMTable.wikitable.treetable").not(".floatThead-table");
  const markedtitle = treetable.find("td[style=\"color: var(--color-blue-highlight);\"]");
  if (typeof markedtitle != "undefined" || markedtitle != null) {
    for (let i = 0; i < markedtitle.length; i++) {
      jq$(markedtitle[i]).removeAttr("style");
    }
  }

  const tablerow = treetable.find("tr[data-tt-id=\"kdom-row-" + id + "\"]");
  treetable.treetable("reveal", "kdom-row-" + id);
  tablerow.find("td").first().css("color", "var(--color-blue-highlight)");
  jq$("html, body").animate({
    scrollTop: (tablerow.offset().top - 250)
  }, 400);
};

KNOWWE.kdomtreetable.collapseAll = function() {
  const treetable = jq$(".renderKDOMTable.wikitable.treetable")[0];
  jq$(treetable).treetable("collapseAll");
};

KNOWWE.core.plugin.attachment = function() {

  return {

    update: function(sectionId, force = false) {
      const params = {
        action: "AttachmentUpdateAction",
        force: force,
        SectionID: sectionId
      };

      const options = {
        url: KNOWWE.core.util.getURL(params),
        fn: function() {
          window.location.reload();
        }
      };
      new _KA(options).send();
    }
  };
}();

KNOWWE.core.plugin.formatterAjax = function(id, actionClass) {

  // the section is edited in the CodeMirror editor or, without it, in the textarea
  const view = KNOWWE.plugin.codeMirrorEditTool?.getView(id);
  const textarea = jq$("#defaultEdit" + id);
  const wikiText = view ? view.state.doc.toString() : textarea.val();

  jq$.ajax("action/" + actionClass, {
    data: {
      SectionID: id,
      wikiText: wikiText
    },
    type: "post",
    cache: false,
    success: function(json) {
      if (view) {
        view.dispatch({changes: {from: 0, to: view.state.doc.length, insert: json.wikiText}});
      } else {
        textarea.val(json.wikiText);
      }
    }
  });

  return;

};

KNOWWE.core.plugin.reloadNamespaceFile = function() {

  return {

    reloadFile: function(namespaceUrl, filename, title) {
      jq$.ajax("action/NamespaceFileReloadAction", {
        type: "post",
        data: {
          namespaceUrl: namespaceUrl,
          filename: filename,
          title: title
        },
        success: function() {
          KNOWWE.notification.success("Success", "You successfully reloaded the namespace file in the attachment.", filename);
          //KNOWWE.core.util.reloadPage();

        },
        error: function() {
          KNOWWE.notification.loadNotifications();
        }
      });
    }
  };
}();

KNOWWE.core.plugin.recompile = function() {

  return {

    init: function() {
      jq$(document).keyup(function(event) {
          let command = null;
          if (event.ctrlKey && event.altKey && event.shiftKey && (event.key === "R" || event.key === "¸")) {
            command = "full";
            KNOWWE.notification.success("Full recompile", "Performing full recompilation of the current page and all compilers.");
          } else if (event.ctrlKey && event.altKey && (event.key === "r" || event.key === "®")) {
            command = "single";
            KNOWWE.notification.success("Recompile", "Recompiling the current page.");
          } else if (event.ctrlKey && event.metaKey && event.key === "r" || event.ctrlKey && event.altKey && event.keyCode === 52) {
            command = "variant";
            KNOWWE.notification.success("Variant recompile", "Recompiling the current page and currently selected variant.");
          } else {
            return;
          }

          event.preventDefault();
          event.stopPropagation();

          KNOWWE.core.plugin.recompileButtons.recompile(command);
        }
      );
    }
  };
}();

KNOWWE.core.plugin.recompileButtons = function() {

  return {
    init: function() {
      if (!jq$(".navigation").exists()) return;
      // only for signed in users, as before it came with the compiler switch (which anonymous users now get as well)
      if (!KNOWWE.helper.isUserKnown()) return;

      let pullRight = jq$(".navigation").children(".nav.nav-pills.pull-right").first();
      let recompileButtons = new Element("li", {
        "id": "recompileButtons"
      });
      let link = new Element("a", {
        "id": "recompileDropdown",
        "href": "#"
      });
      let list = new Element("ul", {
        "id": "recompileButtonsList",
        "class": "dropdown-menu pull-right"
      });

      link.innerHTML = `<i class="fa-solid fa-rotate-right"></i><span>Recompile</span><span class="caret"></span>`;

      let single = "single";
      let variant = "variant";
      let full = "full";

      let singleTooltip = "Recompile current page";
      let variantTooltip = "Recompile all pages of selected variant";
      let fullTooltip = "Recompile all pages of the wiki (all variants)";

      list.innerHTML =
        `<li><a onclick="KNOWWE.core.plugin.recompileButtons.recompile('${single}')"><span class="recompile-buttons">Page<span class ="recompile-buttons-tooltip">${singleTooltip}</span> </span></a></li>` +
        `<li><a onclick="KNOWWE.core.plugin.recompileButtons.recompile('${variant}')"><span class="recompile-buttons">${variant.substring(0, 1).toUpperCase()}${variant.substring(1, variant.length)}<span class ="recompile-buttons-tooltip">${variantTooltip}</span> </span></a></li>` +
        `<li><a onclick="KNOWWE.core.plugin.recompileButtons.recompile('${full}')"><span class="recompile-buttons">${full.substring(0, 1).toUpperCase()}${full.substring(1, full.length)}<span class ="recompile-buttons-tooltip">${fullTooltip}</span> </span></a></li>`;

      KNOWWE.core.plugin.switchCompiler.addHoverAction(recompileButtons);
      recompileButtons.append(list);
      recompileButtons.appendChild(link);
      pullRight.prepend(recompileButtons);


    },


    recompile: function(command) {
      jq$.ajax({
        url: "action/RecompileAction",
        data: {
          command: command,
          title: KNOWWE.helper.getPagename()
        }
      }).always(function() {
        // just refresh, server will wait for compilation to finish before rendering
        window.location.reload();
      });
    }

  };
}();

KNOWWE.core.plugin.switchCompiler = function() {


  let defaultCompilerPrefixKey = "default-compiler";

  function getCompilerListContent(compilers, defaultCompiler) {
    let listInnerText = "";
    for (let compiler of compilers) {
      let icon = "fa-regular fa-circle";
      if (compiler === defaultCompiler) {
        icon = "fa-regular fa-circle-dot";
      }
      let action = `KNOWWE.core.plugin.switchCompiler.setDefaultCompiler('${compiler}')`;
      listInnerText = `${listInnerText}<li><a onclick="${action}"><span class="${icon}" style="padding-right: 5px"></span><span>${compiler}</span></a></li>`;
    }
    return listInnerText;
  }

  return {
    init: function() {
      if (!jq$(".navigation").exists()) return;
      // no sign-in needed: the server offers only the variants whose markup the user may view (none, if fewer than two)

      let pullRight = jq$(".navigation").children(".nav.nav-pills.pull-right").first();
      let compilerSwitch = new Element("li", {
        "id": "compilerSwitch"
      });
      let link = new Element("a", {
        "id": "selectedCompiler",
        "href": "#"
      });
      let list = new Element("ul", {
        "id": "compilerList",
        "class": "dropdown-menu pull-right"
      });
      // get the inner html
      jq$.ajax("action/GetCompilerSwitchContentAction", {
        cache: false,
        dataType: "json",
        success: function(response) {
          if (Object.keys(response).length === 0) return;
          let storedDefaultCompiler = localStorage.getItem(defaultCompilerPrefixKey);
          let defaultCompiler = response.defaultCompiler;
          let compilers = response.compilers;
          if (!storedDefaultCompiler || storedDefaultCompiler === "null" || !compilers.contains(storedDefaultCompiler)) {
            // If default compiler is not stored yet or the stored compiler is not contained in all given compilers,
            // store the default compiler from the server also for the client.
            storedDefaultCompiler = defaultCompiler;
            localStorage.setItem(defaultCompilerPrefixKey, defaultCompiler);
          }
          if (storedDefaultCompiler === defaultCompiler) {
            // If the default compiler of the client and server (for the user) are the same, add the compiler switch.
            let linkContent = `<span class="fa-regular fa-microchip"></span><span>${defaultCompiler}</span>`;
            if (compilers.length > 1) {
              linkContent = `${linkContent}<span class="caret"></span>`;
            }
            link.innerHTML = linkContent;

            if (compilers.length > 1) {
              // only add dropdown to select
              KNOWWE.core.plugin.switchCompiler.addHoverAction(compilerSwitch);
              list.innerHTML = getCompilerListContent(compilers, defaultCompiler);
              compilerSwitch.append(list);
            }
            compilerSwitch.appendChild(link);
            pullRight.prepend(compilerSwitch);
          } else {
            // If the stored default compiler is not the same than the default compiler from the server,
            // set the stored default compiler also for the server.
            // This case should only happen after a restart of the server and the first page is rendered twice.
            KNOWWE.core.plugin.switchCompiler.setDefaultCompiler(storedDefaultCompiler);
          }
          KNOWWE.core.plugin.recompileButtons.init();
        }
      });
    },

    setDefaultCompiler: function(name) {
      jq$.ajax("action/SetDefaultCompilerAction?name=" + name, {
        cache: false,
        dataType: "json",
        success: function() {
          localStorage.setItem(defaultCompilerPrefixKey, name);
          window.location.reload();
        }
      });
    },

    addHoverAction: function(compilerSwitch) {
      jq$(compilerSwitch).hover(function(event) {
        var parent = jq$(this);
        parent.addClass("open");
        if (parent.find("input").length > 0) {
          parent.find("input:first").focus();
        }
        event.preventDefault();
        event.stopPropagation();
        return false;
      }, function(event) {
        var parent = jq$(this);
        if (parent.hasClass("open")) {
          parent.removeClass("open");
        }
        event.preventDefault();
        event.stopPropagation();
      });
    }

  };
}();

KNOWWE.core.plugin.stickyTableHeaders = function() {
  let pageResizeObserver = null;
  let accordionObserver = null;
  let listenersInstalled = false;
  // the floatThead instances by their table: a rerender replaces tables without telling floatThead, so the
  // instances of the tables that are gone have to be destroyed here, otherwise their window handlers pile up
  const floatingTables = new Map();

  function update() {
    window.dispatchEvent(new CustomEvent("resize"));
    window.dispatchEvent(new CustomEvent("scroll"));
  }

  function destroyDetachedTables() {
    floatingTables.forEach(function(instance, table) {
      if (table.isConnected) return;
      floatingTables.delete(table);
      try {
        instance.destroy();
      }
      catch (e) {
        console.warn("Could not release the sticky header of a removed table", e);
      }
    });
  }

  function attachTables() {
    // the tables in a box marked as sticky-header-scroll-container get sticky headers by CSS (see
    // KnowWE-Plugin-Core.css), floatThead would only handle one table filling the box
    const $tables = jq$(".haddock table.sticky-header, .haddock .wikitable").not(".renderKDOMTable")
        .not(".sticky-header-scroll-container table");
    // tables that already have a floating header are skipped by floatThead
    $tables.floatThead({
      top: function() {
        let $header = jq$(".header .navigation");
        let rect = $header[0].getBoundingClientRect();
        return rect.top + rect.height;
      },
      responsiveContainer: function($table) {
        return $table.closest(".zebra-table, .scroll-parent");
      },
      // a table inside a box scrolling vertically (having a max-height) floats its header inside that box,
      // otherwise the header floats along with the page far beyond the visible part of the table, and sticks below
      // the page header as soon as the box is scrolled (an empty result lets the header float with the page);
      // the max-height is required, because horizontal scrolling (overflow-x) also turns overflow-y into auto
      scrollContainer: function($table) {
        return $table.parentsUntil(".page-content").filter(function() {
          const $box = jq$(this);
          return /(auto|scroll)/.test($box.css("overflow-y")) && $box.css("max-height") !== "none";
        }).first();
      },
      zIndex: 400 // has to be < than wiki header, which is 1001
    });
    $tables.each(function() {
      const instance = jq$(this).data("floatThead-attached");
      if (instance) floatingTables.set(this, instance);
    });
  }

  // trigger scroll and resize event for %%accordion animation
  function observeAccordions() {
    if (!accordionObserver) {
      let mutationCallBack = function(mutations) {
        window.requestAnimationFrame(function() {
          update();
          if (mutations[0].target.hasClass("animating")) {
            mutationCallBack(mutations);
          }
        });
      };
      accordionObserver = new MutationObserver(mutationCallBack);
    }
    // observing a heading again does not add it a second time, so headings added by a rerender are covered as well
    document.querySelectorAll(".accordion .panel-heading").forEach(function(heading) {
      accordionObserver.observe(heading, {attributes: true, childList: true, characterData: true});
    });
  }

  // installs everything that listens for changes of the page, must run only once: this is called after every
  // rerender, and listeners added again each time would all fire on every following rerender
  function installListeners() {
    // trigger scroll and resize event to make sure sticky position gets recalculated when page height changes
    KNOWWE.helper.observer.subscribe("afterRerender", update);
    // also add extra event contentChange for every time the site changes
    KNOWWE.helper.observer.subscribe("contentChange", update);
    jq$(".haddock .header").on("transitionend", update);

    // special handling for sidebar, we want to continuously update while animating
    let transitionOngoing = false;
    jq$(".haddock .sidebar").on("transitionstart", function() {
      transitionOngoing = true;

      function continuousUpdate() {
        if (!transitionOngoing) return;
        window.dispatchEvent(new CustomEvent("scroll"));
        window.requestAnimationFrame(continuousUpdate);
      }

      window.requestAnimationFrame(continuousUpdate);
    });
    jq$(".haddock .sidebar").on("transitionend transitioncancel", function() {
      transitionOngoing = false;
      update();
    });

    // The sidebar is resizable and toggles via display:none, both without a css transition on
    // the sidebar itself, so the handlers above do not fire for it. Content may also change its
    // height without any event, e.g. by expanding a <details> element above a table. Watch the
    // width of the page and the height of its content instead (the page itself does not shrink,
    // the skin sets its min-height), that way the headers are recalculated after such changes.
    if (window.ResizeObserver && !pageResizeObserver) {
      let page = document.querySelector(".haddock .page");
      if (page) {
        let content = page.querySelector(".page-content") || page;
        let getSize = function() {
          return page.getBoundingClientRect().width + "x" + content.getBoundingClientRect().height;
        };
        let lastSize = getSize();
        let updateScheduled = false;
        pageResizeObserver = new ResizeObserver(function() {
          let size = getSize();
          if (size === lastSize) return;
          lastSize = size;
          if (updateScheduled) return; // coalesce, resizing produces one event per frame
          updateScheduled = true;
          window.requestAnimationFrame(function() {
            updateScheduled = false;
            update();
          });
        });
        pageResizeObserver.observe(page);
        if (content !== page) pageResizeObserver.observe(content);
      }
    }
  }

  return {
    // called on page load and after every rerender, so everything in here has to be repeatable
    init: function() {
      destroyDetachedTables();
      attachTables();
      observeAccordions();
      if (!listenersInstalled) {
        listenersInstalled = true;
        installListeners();
      }
    }
  };
}();

/* ############################################################### */
/* ------------- Onload Events ---------------------------------- */
/* ############################################################### */
(function init() {
  window.addEvent("domready", _KL.setup);

  if (KNOWWE.helper.loadCheck(["Wiki.jsp"])) {
    window.addEvent("domready", function() {
      KNOWWE.tooltips.enrich();
      KNOWWE.core.plugin.renderKDOM();
      KNOWWE.kdomtreetable.init();
      KNOWWE.core.plugin.recompile.init();
      KNOWWE.plugin.anchor.init();
    });
    jq$(window).on("hashchange", function() {
      KNOWWE.plugin.anchor.init();
    });
  }
}());

KNOWWE.helper.observer.subscribe("afterRerender", function() {
  KNOWWE.tooltips.enrich(this);
  KNOWWE.core.plugin.objectinfo.lookUp(this);
  KNOWWE.core.plugin.stickyTableHeaders.init();
});

jq$(function() {
  KNOWWE.helper.cleanupLocalSectionStorage();
  KNOWWE.core.plugin.switchCompiler.init();
  KNOWWE.core.plugin.stickyTableHeaders.init();
  KNOWWE.plugin.listSection.initListSectionFilter();
  KNOWWE.plugin.listFilter.initAutoCompletion();
});
