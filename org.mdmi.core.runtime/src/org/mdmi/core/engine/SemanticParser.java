/*
 * MDIX - Model Driven Message Interoperability Runtime.
 * ...
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package org.mdmi.core.engine;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.Stack;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.apache.commons.lang3.tuple.Pair;
import org.eclipse.emf.common.util.EList;
import org.json.simple.JSONObject;
import org.mdmi.Bag;
import org.mdmi.Choice;
import org.mdmi.DTCChoice;
import org.mdmi.DTCStructured;
import org.mdmi.Field;
import org.mdmi.LeafSyntaxTranslator;
import org.mdmi.MDMIDatatype;
import org.mdmi.MessageGroup;
import org.mdmi.MessageModel;
import org.mdmi.Node;
import org.mdmi.SemanticElement;
import org.mdmi.SemanticElementRelationship;
import org.mdmi.SemanticElementType;
import org.mdmi.core.ElementValueSet;
import org.mdmi.core.IElementValue;
import org.mdmi.core.ISemanticParser;
import org.mdmi.core.ISyntaxNode;
import org.mdmi.core.IValue;
import org.mdmi.core.MdmiException;
import org.mdmi.core.MdmiUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SemanticParser implements ISemanticParser {

	private static Logger logger = LoggerFactory.getLogger(SemanticParser.class);

	private static Map<String, SemanticInterpreter> semanticRollupInterpreters = new HashMap<>();

	private static String parseFunctionName(String rule) {

		String[] content = rule.split(":");

		if (content.length == 2) {
			return content[1];
		} else {
			return "invalidfunctionmapping";
		}
	}

	MessageGroup sourceMessageGroup = null;

	private ElementValueSet valueSet;

	/**
	 * @param messageGroup
	 */
	public SemanticParser(MessageGroup messageGroup) {
		this.sourceMessageGroup = messageGroup;
	}

	public void printElementTree(List<IElementValue> elementValues) {
		Set<String> printedIds = new HashSet<>();

		for (IElementValue elementValue : elementValues) {
			if (elementValue.getParent() == null) {
				printElementTree(elementValue, 0, printedIds);
			}
		}

		// Verify that every element in the original list was printed
		for (IElementValue elementValue : elementValues) {
			String uniqueId = elementValue.getUniqueId();

			if (!printedIds.contains(uniqueId)) {
				System.out.println("NOT PRINTED: " + getSemanticName(elementValue) + " [uniqueId=" + uniqueId + "]");
			}
		}

		System.out.println("Total elements: " + elementValues.size());
		System.out.println("Printed elements: " + printedIds.size());
		System.out.println("All elements printed: " + (printedIds.size() == elementValues.size()));
	}

	private void printElementTree(IElementValue elementValue, int depth, Set<String> printedIds) {

		if (elementValue == null) {
			return;
		}

		String uniqueId = elementValue.getUniqueId();

		// Prevent duplicate printing and infinite recursion
		if (!printedIds.add(uniqueId)) {
			return;
		}

		String indent = "  ".repeat(depth);

		System.out.println(indent + getSemanticName(elementValue) + " [uniqueId=" + uniqueId + "]");

		if (elementValue.getChildren() != null) {
			for (IElementValue child : elementValue.getChildren()) {
				printElementTree(child, depth + 1, printedIds);
			}
		}
	}

	private String getSemanticName(IElementValue elementValue) {
		return elementValue.getSemanticElement() != null
				? elementValue.getSemanticElement().getName()
				: "null";
	}

	@Override
	public void buildSemanticModel(MessageModel mdl, ISyntaxNode yroot, ElementValueSet eset, Properties properties,
			JSONObject values) {

		StopWatch watch = new StopWatch();
		watch.start();

		if (mdl == null || yroot == null || eset == null) {
			throw new IllegalArgumentException("Null argument!");
		}
		this.valueSet = eset;

		Node root = mdl.getSyntaxModel().getRoot();
		if (root != yroot.getNode()) {
			throw new MdmiException(
				"Invalid root node, expected {0}, found {1}.", root.getName(), (yroot.getNode() == null
						? "null"
						: yroot.getNode().getName()));
		}

		List<XElementValue> initialElements = new ArrayList<>();
		if (values != null) {
			initialElements.addAll(setInitialValues(mdl, values));
		}

		getElements((YNode) yroot);
		logSplit(watch, "getElements");

		// printElementTree(valueSet.getAllElementValues());

		for (IElementValue xe : valueSet.getAllElementValues()) {
			setRelations((XElementValue) xe);
		}
		logSplit(watch, "set relationships");

		// printElementTree(valueSet.getAllElementValues());

		List<IElementValue> foundElements = new ArrayList<>();
		for (IElementValue ses : eset.getAllElementValues()) {
			if (isContainerWithParent(ses)) {
				foundElements.add(ses);
			}
		}

		logSplit(watch, "collect container elements (found=" + foundElements.size() + ")");

		// Execute computed outs at the root level

		for (SemanticElement semanticElement : mdl.getElementSet().getSemanticElements()) {
			if (!semanticElement.isMultipleInstances()) {
				if (semanticElement.isComputedOut()) {
					XElementValue xe = new XElementValue(semanticElement, valueSet);
					getSemanticInterpreter().update(semanticElement.getName() + "_COMPUTEDOUT", xe);
				}
			}
		}

		for (IElementValue elementValue : foundElements) {
			processComputedChildren(elementValue, eset, properties);
		}

		logSplit(watch, "process computed semantic elements");

		for (IElementValue elementValue : valueSet.getAllElementValues()) {
			if (elementValue.getParent() == null && !initialElements.contains(elementValue)) {
				for (IElementValue initial : initialElements) {
					initial.setParent(elementValue);
					elementValue.addChild(initial);
				}
			}
		}
		logSplit(watch, "set parents");

		// Iterate over a snapshot because XElementValue.clone(true) adds the clone to the
		// owner ElementValueSet, which would modify the underlying list during traversal.
		List<IElementValue> valuesToProcess = new ArrayList<>(eset.getAllElementValues());
		ListIterator<IElementValue> iterator = valuesToProcess.listIterator();
		while (iterator.hasNext()) {
			IElementValue ses = iterator.next();
			if (ses.getSemanticElement() != null) {
				SemanticElementRelationship cascade = ses.getSemanticElement().getRelationshipByName("CASCADE");
				if (cascade != null) {
					if (cascade.getRelatedSemanticElement() != null) {
						boolean found = false;
						IElementValue theParent = ses.getParent();
						while (!found) {
							if (theParent == null) {
								break;
							}
							XElementValue target = null;

							for (IElementValue ced : theParent.getChildren()) {

								if (ced.getSemanticElement() != null) {
									if (ced.getSemanticElement().getName().equals(
										cascade.getRelatedSemanticElement().getName())) {
										target = (XElementValue) ced;
										XElementValue clone = ((XElementValue) ses).clone(true);
										target.addChild(clone);
										clone.setParent(target);
										found = true;

									}

								}

							}

							if (!found) {
								// found = true;
								// XElementValue clone = ((XElementValue) ses).clone(true);
								// target.addChild(clone);
								// clone.setParent(ses);
								// } else {
								theParent = theParent.getParent();
							} else {
								ses.getOwner().getAllElementValues().remove(ses);
								// ses = null;
								// EcoreUtil.delete(ses);
							}

						}

					}

				}

			}

		}

	}

	/* --- Helpers --- */

	private void logSplit(StopWatch watch, String phase) {
		watch.split();
		logger.trace("buildSemanticModel - {} {}", phase, watch.toSplitString());
	}

	private boolean isContainerWithParent(IElementValue ses) {
		return "container".equalsIgnoreCase(ses.getSemanticElement().getDatatype().getName()) &&
				ses.getParent() != null;
	}

	private void processComputedChildren(IElementValue elementValue, ElementValueSet eset, Properties properties) {
		if (elementValue.getSemanticElement() == null)
			return;

		for (SemanticElement child : elementValue.getSemanticElement().getChildren()) {
			if (child.isComputed() && !child.isNullFlavor()) {
				setComputedValue(elementValue, child, eset, properties);
			}
			if (child.isComputedOut()) {
				setComputedOutValue(
					child, properties, child.getParent() != null
							? elementValue
							: null);
			}
		}
	}

	/**
	 * @param sourceMessageGroup
	 */

	@Override
	public ISyntaxNode createNewSyntacticModel(MessageModel mdl, ElementValueSet eset, Properties properties) {
		Node root = mdl.getSyntaxModel().getRoot();
		if (root.getMinOccurs() != 1 || root.getMaxOccurs() != 1) {
			logger.error("Invalid mapping for root node  " + MdmiUtil.getNodePath(root));
		}
		YNode yroot = createYNode(root);
		updateSyntacticModel(mdl, eset, yroot, properties);
		return yroot;
	}

	private YNode createYNode(Node node) {
		if (node instanceof Bag) {
			return new YBag((Bag) node, null);
		}
		if (node instanceof Choice) {
			return new YChoice((Choice) node, null);
		}
		return new YLeaf((LeafSyntaxTranslator) node, null);
	}

	/**
	 * Ensure the child of the specified parent exists, at the given index.
	 * Return the ynode at the given index. Will create it if necessary.
	 *
	 * @param parent
	 *            The parent ynode.
	 * @param node
	 *            The child type.
	 * @param index
	 *            The index of the child in the parent children of the same type.
	 * @return The ynode at the requested index (may be creating it if need be).
	 */
	private YNode ensureYNodeExists(YNode parent, Node node, int index) {
		if (parent instanceof YBag) {
			return ensureForContainer((YBag) parent, node, index);
		} else if (parent instanceof YChoice) {
			return ensureForChoice((YChoice) parent, node, index);
		} else {
			throw new IllegalArgumentException("Invalid state: parent is a leaf!");
		}
	}

	private YNode ensureForContainer(YBag ybag, Node node, int index) {
		List<YNode> ynodes = getYNodes(ybag, node);

		while (ynodes.size() <= index) {
			YNode ynode = createYNode(node, ybag);
			ybag.addYNode(ynode);
			ynodes = getYNodes(ybag, node);
		}
		return ynodes.get(index);
	}

	private YNode ensureForChoice(YChoice ychoice, Node node, int index) {
		if (ychoice.getChosenNode() != node) {
			ychoice.forceChoice(null);
		}

		List<YNode> ynodes = ychoice.getYNodes();
		while (ynodes.size() <= index) {
			YNode ynode = createYNode(node, ychoice);
			ychoice.addYNode(ynode);
			ynodes = ychoice.getYNodes();
		}
		return ynodes.get(index);
	}

	@SuppressWarnings("unchecked")
	private List<YNode> getYNodes(YBag ybag, Node node) {
		if (node instanceof Bag) {
			return ybag.getYNodesForNode(node);
		} else if (node instanceof Choice) {
			return ybag.getYNodesForNode(node);
		} else {
			return ybag.getYNodesForNode(node);
		}
	}

	private YNode createYNode(Node node, YNode parent) {
		if (node instanceof Bag) {
			return new YBag((Bag) node, parent);
		} else if (node instanceof Choice) {
			return new YChoice((Choice) node, parent);
		} else {
			return new YLeaf((LeafSyntaxTranslator) node, parent);
		}
	}

	private void getChoiceElement(YChoice ychoice, XElementValue owner) {

		ychoice.getChoice();

		for (YNode y : ychoice.getYNodes()) {

			if (y.getNode().getSemanticElement() != null) {
				getMappedElement(y, owner);
			}

		}

	}

	private void getChoiceElement(YChoice ychoice, XElementValue owner, ElementValueSet eset) {
		SemanticElement me = ychoice.getChoice().getSemanticElement();
		if (me == null) {
			throw new IllegalArgumentException(
				"Missing Semantic Elements for " + MdmiUtil.getNodePath(ychoice.getNode()));
		}
		XElementValue xe = new XElementValue(me, eset);
		if (owner != null) {
			owner.addChild(xe);
		}

		MDMIDatatype dt = me.getDatatype();
		if (!dt.isChoice()) {
			throw new MdmiException(
				"Invalid mapping for node cccc {0}, expected datatype choice, found {1}.",
				MdmiUtil.getNodePath(ychoice.getNode()), dt.toString());
		}

		try {
			XDataChoice xc = new XDataChoice(xe.getXValue());
			xe.getXValue().addValue(xc);

			ArrayList<YNode> yns = ychoice.getYNodes();
			for (YNode yn : yns) {
				Node n = yn.getNode();
				if (n.getSemanticElement() != null) {
					for (YNode yyn : yns) {
						getMappedElement(yyn, xe, eset);
					}
					break; // we found the choice
				} else {
					String fieldName = n.getFieldName();
					if (null != fieldName) {
						XValue xv = xc.setXValue(fieldName);
						for (YNode yyn : yns) {
							getValue(yyn, xv, xe, eset);
						}
						break; // we found the choice
					}
				}
			}
		} catch (Throwable throwable) {
			throw new MdmiException(throwable, "Error proccessing node " + MdmiUtil.getNodePath(ychoice.getNode()));
		}
	}

	private MDMIDatatype getDatatype(Node node) {
		ArrayList<String> fns = new ArrayList<>();
		Node n = node;
		while (n.getSemanticElement() == null) {
			fns.add(0, n.getFieldName());
			n = n.getParentNode();
		}

		MDMIDatatype dt = n.getSemanticElement().getDatatype();
		for (int i = 0; i < fns.size(); i++) {
			String fieldName = fns.get(i);
			Field f = null;
			if (dt.isStruct()) {
				DTCStructured dts = (DTCStructured) dt;
				f = dts.getField(fieldName);
			} else if (dt.isChoice()) {
				DTCChoice dtc = (DTCChoice) dt;
				f = dtc.getField(fieldName);
			}
			if (f == null) {
				throw new MdmiException("Invalid construct for node " + MdmiUtil.getNodePath(node));
			}
			dt = f.getDatatype();
		}
		return dt;
	}

	private void getElements(YNode yroot) {
		Node node = yroot.getNode();

		SemanticElement me = node.getSemanticElement();
		if (me == null) {
			if (yroot instanceof YBag) {
				YBag y = (YBag) yroot;
				LinkedList<YNode> yns = y.getYNodes();
				for (YNode yn : yns) {
					getElements(yn);
				}
			} else if (yroot instanceof YChoice) {
				YChoice y = (YChoice) yroot;
				ArrayList<YNode> yns = y.getYNodes();
				for (YNode yn : yns) {
					getElements(yn);
				}
			}
		} else {
			getMappedElement(yroot, null);
		}
	}

	String getFullPathForNode(Node n) {
		if (n.getParentNode() == null) {
			return n.getLocation();
		} else {
			return getFullPathForNode(n.getParentNode()) + "/" + n.getLocation();
		}
	}

	private void getMappedElement(YNode yroot, XElementValue owner) {
		if (yroot.isLeaf()) {
			getSimpleElement((YLeaf) yroot, owner);
		} else if (yroot.isChoice()) {
			getChoiceElement((YChoice) yroot, owner);
		} else if (yroot.isBag()) { // Bag
			getStructElement((YBag) yroot, owner);
		} else {
			throw new IllegalArgumentException("Invalid YNode!");
		}
	}

	private void getMappedElement(YNode yroot, XElementValue owner, ElementValueSet eset) {
		if (yroot.isLeaf()) {
			getSimpleElement((YLeaf) yroot, owner, eset);
		} else if (yroot.isChoice()) {
			getChoiceElement((YChoice) yroot, owner, eset);
		} else if (yroot.isBag()) { // Bag
			getStructElement((YBag) yroot, owner, eset);
		} else {
			throw new IllegalArgumentException("Invalid YNode!");
		}
	}

	SemanticElement getNormalContainer(SemanticElement se) {

		if (se.getSemanticElementType().equals(SemanticElementType.NORMAL)) {
			return se;
		} else {
			if (se.getParent() != null) {
				if (se.getParent() != null &&
						se.getParent().getSemanticElementType().equals(SemanticElementType.NORMAL)) {
					return se.getParent();
				} else {
					return getNormalContainer(se.getParent());
				}
			}
		}
		return null;

	}

	void getPath(Stack<Node> bags, Node container, Node child) {

		if (child == null || container == null) {
			return;
		}
		bags.push(child);
		if (child.getParentNode() != null && container != null && !container.equals(child.getParentNode())) {
			getPath(bags, container, child.getParentNode());
		}
	}

	SemanticElement getRoot(SemanticElement child) {
		if (child.getParent() == null) {
			return child;
		} else {
			return getRoot(child.getParent());
		}
	}

	private SemanticInterpreter getSemanticInterpreter() {
		String key = sourceMessageGroup.getName() + "__SEMANTICINTERPRETER__" +
				sourceMessageGroup.getModels().get(0).getMessageModelName();

		if (!semanticRollupInterpreters.containsKey(key)) {
			semanticRollupInterpreters.put(key, new SemanticInterpreter(sourceMessageGroup));
		}

		return semanticRollupInterpreters.get(key);
	}

	/**
	 * Searches the subtree rooted at {@code node} for an existing {@link XElementValue}
	 * whose semantic element name matches {@code semanticName}.
	 */
	private XElementValue findInSubtree(XElementValue node, String semanticName) {
		for (IElementValue child : node.getChildren()) {
			if (child.getSemanticElement().getName().equals(semanticName)) {
				return (XElementValue) child;
			}
			if (child instanceof XElementValue) {
				XElementValue found = findInSubtree((XElementValue) child, semanticName);
				if (found != null) {
					return found;
				}
			}
		}
		return null;
	}

	private void ensureSemanticParentChain(XElementValue owner, XElementValue xe) {
		SemanticElement xeSemantic = xe.getSemanticElement();
		SemanticElement ownerSemantic = owner.getSemanticElement();

		if (xeSemantic.getParent() == null || xeSemantic.getParent().getName().equals(ownerSemantic.getName())) {
			owner.addChild(xe);
			xe.setParent(owner);
			return;
		}

		// Build the ancestor chain from xe's immediate semantic parent up to (but not
		// including) owner's semantic element, collected in order from owner-side down.
		// This avoids recursive container creation which causes StackOverflowError.
		List<SemanticElement> chain = new ArrayList<>();
		SemanticElement cursor = xeSemantic.getParent();
		int guard = 64;
		while (cursor != null && !cursor.getName().equals(ownerSemantic.getName()) && --guard > 0) {
			chain.add(0, cursor); // prepend so index 0 is closest to owner
			cursor = cursor.getParent();
		}

		if (cursor == null || guard == 0) {
			// Semantic parent chain does not reach owner — fall back to direct attachment
			logger.debug(
				"ensureSemanticParentChain: parent chain does not reach owner=" + ownerSemantic.getName() + " for xe=" +
						xeSemantic.getName() + ", attaching directly");
			owner.addChild(xe);
			xe.setParent(owner);
			return;
		}

		// Walk chain top-down, finding or creating each intermediate container
		XElementValue current = owner;
		for (SemanticElement level : chain) {
			XElementValue next = findInSubtree(current, level.getName());
			if (next == null) {
				next = new XElementValue(level, valueSet);
				logger.debug(
					"ensureSemanticParentChain: creating container=" + level.getName() + " under current=" +
							current.getSemanticElement().getName());
				current.addChild(next);
				next.setParent(current);
			}
			current = next;
		}

		current.addChild(xe);
		xe.setParent(current);
	}

	private void getSimpleElement(YLeaf yleaf, XElementValue owner) {

		SemanticElement me = yleaf.getLeaf().getSemanticElement();
		if (me == null) {
			throw new MdmiException("Null SE for node {0}", MdmiUtil.getNodePath(yleaf.getNode()));
		}
		XElementValue xe = new XElementValue(me, valueSet);
		if (owner != null) {
			ensureSemanticParentChain(owner, xe);
		}

		MDMIDatatype dt = me.getDatatype();
		if (!(dt.isSimple() || dt.isExternal())) {
			if ((!"InstanceIdentifier".equals(dt.getName())) && (!"Telecom".equals(dt.getName()))) {
				throw new MdmiException("Invalid mapping for node " + MdmiUtil.getNodePath(yleaf.getNode()));
			}
		}

		try {
			String value = yleaf.getValue();
			String format = yleaf.getLeaf().getFormat();
			xe.getXValue().addValue(value);
		} catch (Throwable throwable) {
			throw new MdmiException("Error proccessing node " + MdmiUtil.getNodePath(yleaf.getNode()), throwable);
		}
	}

	private void getSimpleElement(YLeaf yleaf, XElementValue owner, ElementValueSet eset) {
		SemanticElement me = yleaf.getLeaf().getSemanticElement();
		if (me == null) {
			throw new MdmiException("Null SE for node {0}", MdmiUtil.getNodePath(yleaf.getNode()));
		}
		XElementValue xe = new XElementValue(me, eset);
		if (owner != null) {
			owner.addChild(xe);
		}

		MDMIDatatype dt = me.getDatatype();
		if (!(dt.isSimple() || dt.isExternal())) {
			throw new MdmiException("Invalid mapping for node bbbb " + MdmiUtil.getNodePath(yleaf.getNode()));
		}

		try {
			String value = yleaf.getValue();
			String format = yleaf.getLeaf().getFormat();

			xe.getXValue().addValue(value);
		} catch (Throwable throwable) {
			throw new MdmiException("Error proccessing node " + MdmiUtil.getNodePath(yleaf.getNode()), throwable);
		}
	}

	private void getStructElement(YBag ybag, XElementValue owner) {
		SemanticElement me = ybag.getBag().getSemanticElement();
		if (me == null) {
			throw new IllegalArgumentException("Missing Semantic Elements for " + MdmiUtil.getNodePath(ybag.getNode()));
		}
		XElementValue xe = new XElementValue(me, valueSet);
		if (owner != null) {
			owner.addChild(xe);
		}

		MDMIDatatype dt = me.getDatatype();
		if (dt == null || !dt.isStruct()) {
			return;
		}

		try {
			XDataStruct xs = new XDataStruct(xe.getXValue(), true);
			xe.getXValue().addValue(xs);

			LinkedList<YNode> yns = ybag.getYNodes();
			for (YNode yn : yns) {

				Node n = yn.getNode();
				if (n.getSemanticElement() != null) {
					getMappedElement(yn, xe);
				} else if (yn instanceof YChoice) {
					getMappedElement(yn, xe);
				} else {
					Stack<Node> nodes = new Stack<>();
					Node currentNode = n;

					while (currentNode != null && currentNode.getSemanticElement() == null) {
						nodes.push(currentNode);
						currentNode = currentNode.getParentNode();
					}

					String fieldName = n.getFieldName();
					if (fieldName == null) {
						continue; // will ignore it for now, assuming unmapped syntax node
					}
					XValue xv = null;
					while (!nodes.isEmpty()) {
						Node nn = nodes.pop();
						if (xv != null && xv.getValue() != null) {
							try {
								xv = ((XDataStruct) xv.getValue()).getXValue(nn.getFieldName());
							} catch (ClassCastException cce) {

							}

						} else {
							if (nn.getFieldName() != null) {
								xv = xs.getXValue(nn.getFieldName());
							}
						}

					}

					if (xv != null) {
						getValue(yn, xv, xe);
					}
				}
			}
		} catch (

		Throwable throwable) {

			throw new MdmiException(
				throwable,
				"Error proccessing node " + me.getName() + " at location " + MdmiUtil.getNodePath(ybag.getNode()));
		}
	}

	private void getStructElement(YBag ybag, XElementValue owner, ElementValueSet eset) {
		SemanticElement me = ybag.getBag().getSemanticElement();
		if (me == null) {
			throw new IllegalArgumentException("Missing Semantic Elements for " + MdmiUtil.getNodePath(ybag.getNode()));
		}
		XElementValue xe = new XElementValue(me, eset);
		if (owner != null) {
			owner.addChild(xe);
		}

		MDMIDatatype dt = me.getDatatype();
		if (dt == null || !dt.isStruct()) {
			throw new MdmiException("Invalid mapping for node dddd " + MdmiUtil.getNodePath(ybag.getNode()));
		}

		try {
			XDataStruct xs = new XDataStruct(xe.getXValue());
			xe.getXValue().addValue(xs);

			LinkedList<YNode> yns = ybag.getYNodes();
			for (YNode yn : yns) {
				Node n = yn.getNode();
				if (n.getSemanticElement() != null) {
					getMappedElement(yn, xe, eset);
				} else {
					String fieldName = n.getFieldName();
					if (fieldName == null) {
						continue; // will ignore it for now, assuming unmapped syntax node
					}
					XValue xv = xs.getXValue(fieldName);
					if (xv == null) {
						throw new MdmiException(
							"Invalid mapping for node eee " + fieldName + " --- for type " +
									xs.getDatatype().getName() + MdmiUtil.getNodePath(ybag.getNode()));
					}
					getValue(yn, xv, xe, eset);
				}
			}
		} catch (Throwable throwable) {
			throw new MdmiException(throwable, "Error proccessing node " + MdmiUtil.getNodePath(ybag.getNode()));
		}
	}

	private void getValue(YNode yroot, XValue xv, XElementValue owner) {
		if (yroot.isLeaf()) {
			getValueLeaf((YLeaf) yroot, xv);
		} else if (yroot.isChoice()) {
			getValueChoice((YChoice) yroot, xv, owner);
		} else if (yroot.isBag()) { // Bag
			getValueStruct((YBag) yroot, xv, owner);
		} else {
			throw new IllegalArgumentException("Invalid YNode!");
		}
	}

	private void getValue(YNode yroot, XValue xv, XElementValue owner, ElementValueSet eset) {
		if (yroot.isLeaf()) {
			getValueLeaf((YLeaf) yroot, xv);
		} else if (yroot.isChoice()) {
			getValueChoice((YChoice) yroot, xv, owner, eset);
		} else if (yroot.isBag()) { // Bag
			getValueStruct((YBag) yroot, xv, owner, eset);
		} else {
			throw new IllegalArgumentException("Invalid YNode!");
		}
	}

	private void getValueChoice(YChoice ychoice, XValue xv, XElementValue owner) {
		MDMIDatatype dt = xv.getDatatype();
		if (!dt.isChoice()) {
			throw new MdmiException("Invalid mapping for node " + MdmiUtil.getNodePath(ychoice.getNode()));
		}
		XDataChoice xc = new XDataChoice(xv);
		xv.addValue(xc);

		ArrayList<YNode> yns = ychoice.getYNodes();
		if (yns.size() > 0) { // otherwise its an empty choice
			YNode yn0 = yns.get(0);
			Node n = yn0.getNode();
			if (n.getSemanticElement() != null) {
				for (YNode yn : yns) {
					getMappedElement(yn, owner);
				}
			} else {
				String fieldName = n.getFieldName();
				XValue xvalue = xc.setXValue(fieldName);
				for (YNode yn : yns) {
					getValue(yn, xvalue, owner);
				}
			}
		}
	}

	private void getValueChoice(YChoice ychoice, XValue xv, XElementValue owner, ElementValueSet eset) {
		MDMIDatatype dt = xv.getDatatype();
		if (!dt.isChoice()) {
			throw new MdmiException("Invalid mapping for node hhh " + MdmiUtil.getNodePath(ychoice.getNode()));
		}
		XDataChoice xc = new XDataChoice(xv);
		xv.addValue(xc);

		ArrayList<YNode> yns = ychoice.getYNodes();
		if (yns.size() > 0) { // otherwise its an empty choice
			YNode yn0 = yns.get(0);
			Node n = yn0.getNode();
			if (n.getSemanticElement() != null) {
				for (YNode yn : yns) {
					getMappedElement(yn, owner, eset);
				}
			} else {
				String fieldName = n.getFieldName();
				XValue xvalue = xc.setXValue(fieldName);
				for (YNode yn : yns) {
					getValue(yn, xvalue, owner, eset);
				}
			}
		}
	}

	private void getValueLeaf(YLeaf yleaf, XValue xv) {
		MDMIDatatype dt = xv.getDatatype();
		if (dt == null || !(dt.isSimple() || dt.isExternal())) {
			return;
		}

		try {
			String value = yleaf.getValue();
			String format = yleaf.getLeaf().getFormat();

			xv.addValue(value);

		} catch (Throwable throwable) {
			throw new MdmiException("Error proccessing node " + MdmiUtil.getNodePath(yleaf.getNode()), throwable);
		}
	}

	private void getValueStruct(YBag ybag, XValue xv, XElementValue owner) {
		MDMIDatatype dt = xv.getDatatype();
		if (!dt.isStruct()) {
			return;
		}
		XDataStruct xs = new XDataStruct(xv);
		xv.addValue(xs);

		LinkedList<YNode> yns = ybag.getYNodes();
		for (YNode yn : yns) {
			Node n = yn.getNode();
			if (n.getSemanticElement() != null) {
				getMappedElement(yn, owner);
			} else {
				String fieldName = n.getFieldName();
				XValue xvalue = xs.getXValue(fieldName);
				if (xvalue == null) {
					throw new MdmiException("Invalid mapping for node " + MdmiUtil.getNodePath(ybag.getNode()));
				}
				getValue(yn, xvalue, owner);
			}
		}
	}

	private void getValueStruct(YBag ybag, XValue xv, XElementValue owner, ElementValueSet eset) {
		MDMIDatatype dt = xv.getDatatype();
		if (!dt.isStruct()) {
			throw new MdmiException("Invalid mapping for node iiii " + MdmiUtil.getNodePath(ybag.getNode()));
		}
		XDataStruct xs = new XDataStruct(xv);
		xv.addValue(xs);

		LinkedList<YNode> yns = ybag.getYNodes();
		for (YNode yn : yns) {
			Node n = yn.getNode();
			if (n.getSemanticElement() != null) {
				getMappedElement(yn, owner, eset);
			} else {
				String fieldName = n.getFieldName();
				XValue xvalue = xs.getXValue(fieldName);
				if (xvalue == null) {
					throw new MdmiException("Invalid mapping for node jjj " + MdmiUtil.getNodePath(ybag.getNode()));
				}
				getValue(yn, xvalue, owner, eset);
			}
		}
	}

	/**
	 * normalizeSemanticContainers - makes sure the appropriate semantic container chain is established
	 * during creation some semantic elements will be owned not by the direct sementic parent container but the grand parent element
	 * because the parent container is not part of the source message mapping
	 *
	 * So walk the children and if the semantic parent does not match the current parent add a new instance and connect the dots
	 *
	 *
	 * @param elementValueSet
	 * @param parent
	 * @param iterator
	 */
	void normalizeSemanticContainers(ElementValueSet elementValueSet, IElementValue parent,
			ListIterator<IElementValue> iterator) {
		logger.trace(
			"=== normalizeSemanticContainers START parent=" + parent.getName() + "(" + parent.getUniqueId() +
					") semanticElement=" + parent.getSemanticElement().getName() + " childrenCount=" +
					parent.getChildren().size());

		ArrayList<IElementValue> remove = new ArrayList<>();
		for (IElementValue child : parent.getChildren()) {
			SemanticElement childSemantic = child.getSemanticElement();
			SemanticElement expectedParentSemantic = childSemantic.getParent();
			SemanticElement actualParentSemantic = parent.getSemanticElement();

			logger.trace(
				"CHECK CHILD child=" + child.getName() + "(" + child.getUniqueId() + ") childSemantic=" +
						childSemantic.getName() + " expectedParentSemantic=" + (expectedParentSemantic != null
								? expectedParentSemantic.getName()
								: "null") +
						" actualParentSemantic=" + actualParentSemantic.getName());

			if (expectedParentSemantic == null) {
				logger.trace("  -> expectedParentSemantic is null, skipping child");
				continue;
			}

			if (!expectedParentSemantic.getUniqueId().equals(actualParentSemantic.getUniqueId())) {
				logger.trace(
					"  -> MISMATCH: child semantic parent '" + expectedParentSemantic.getName() +
							"' does not match current parent '" + actualParentSemantic.getName() + "'");

				String containerKey = expectedParentSemantic.getName();

				IElementValue targetElementValue = null;
				for (IElementValue xxx : child.getParent().getChildren()) {
					if (xxx.getSemanticElement().getName().equals(expectedParentSemantic.getName())) {
						targetElementValue = xxx;
					}

				}
				if (targetElementValue == null) {
					logger.trace(" -> CONTAINER NOT FOUND: creating new container for " + containerKey);
					targetElementValue = new XElementValue(expectedParentSemantic, elementValueSet, iterator);
					// containers.put(containerKey, x);
					parent.addChild(targetElementValue);
					targetElementValue.setParent(parent);
					logger.trace(
						" -> CONTAINER CREATED: parent=" + parent.getName() + "(" + parent.getUniqueId() +
								") added container=" + targetElementValue.getName() + "(" +
								targetElementValue.getUniqueId() + ")");
					// } else {
					// logger.trace(" -> CONTAINER FOUND: existing container=" + containerKey + " uniqueId=" +
					// containers.get(containerKey).getUniqueId());
				}

				// IElementValue targetElementValue; // = NUcontainers.get(containerKey);

				logger.trace(
					"  -> MOVE CHILD: from parent=" + parent.getName() + "(" + parent.getUniqueId() +
							") to container=" + targetElementValue.getName() + "(" + targetElementValue.getUniqueId() +
							") child=" + child.getName() + "(" + child.getUniqueId() + ")");

				targetElementValue.addChild(child);
				child.setParent(targetElementValue);
				remove.add(child);
			} else {
				logger.trace("  -> MATCH: child stays under parent " + actualParentSemantic.getName());
			}
		}

		logger.trace("=== remove loop count=" + remove.size());
		for (IElementValue r : remove) {
			logger.trace(
				"REMOVE child from parent=" + parent.getName() + "(" + parent.getUniqueId() + ") child=" + r.getName() +
						"(" + r.getUniqueId() + ")");
			parent.removeChild(r);
		}

		logger.trace(
			"=== normalizeSemanticContainers END parent=" + parent.getName() + "(" + parent.getUniqueId() +
					") childrenCount=" + parent.getChildren().size());
	}

	private void setComputedOutValue(SemanticElement se, Properties properties, IElementValue parent) {
		se.getComputedOutValue().getExpression();
		se.getComputedOutValue().getLanguage();

		XElementValue xe = null;
		for (IElementValue child : parent.getChildren()) {
			if (child.getSemanticElement().getName().equals(se.getName())) {
				xe = (XElementValue) child;
			}
		}
		if (xe == null) {
			xe = new XElementValue(se, valueSet);
		}

		if (parent != null) {
			xe.setParent(parent);
			parent.addChild(xe);
		}

		getSemanticInterpreter().update(se.getName() + "_COMPUTEDOUT", xe);

	}

	private IElementValue findChildBySemanticElement(IElementValue parentElement, SemanticElement semanticElement) {

		if (parentElement == null || semanticElement == null) {
			return null;
		}

		String uniqueId = semanticElement.getUniqueId();

		for (IElementValue child : parentElement.getChildren()) {
			if (child.getSemanticElement() != null && uniqueId.equals(child.getSemanticElement().getUniqueId())) {
				return child;
			}

			IElementValue result = findChildBySemanticElement(child, semanticElement);

			if (result != null) {
				return result;
			}
		}

		return null;
	}

	/**
	 *
	 * @implNote Need to revisit the computed value
	 *
	 *           SEMANTICROLLUP
	 *           Simplify option - use a rule such a set field
	 *           Optimize by putting map roll ups into script library
	 *           Support Structure to Structure for roll ups
	 *
	 *
	 * @param computedInSE
	 * @param elementValueSet
	 * @param properties
	 */
	@SuppressWarnings("deprecation")
	private void setComputedValue(IElementValue parentElement, SemanticElement computedInSE,
			ElementValueSet elementValueSet, Properties properties) {

		String rule = computedInSE.getComputedValue().getExpression();
		computedInSE.getComputedValue().getLanguage();
		HashMap<IElementValue, ArrayList<IElementValue>> valuesByParent = new HashMap<>();
		HashMap<SemanticElement, String> rulesBySemanticElement = new HashMap<>();

		if (rule.equals("SEMANTICROLLUP")) {
			/*
			 * SEMANTICROLLUP provides a mechanism for multiple local semantic elements be "rolled up" into one normal semantic
			 * element based on semantic relationships
			 * This is currently required for when content is related but syntactically mixed in with other elements
			 * for instance religionCode and religionName are not isolated and the syntax processors do not currently
			 * provide overlapped matching - perhaps supporting more sophisticated matching is required but now this is
			 * an isolated requirement
			 *
			 * <pid>2939;19</pid>
			 * <religionCode>urn:va:pat-religion:99</religionCode>
			 * <religionName>ROMAN CATHOLIC CHURCH</religionName>
			 * <scPercent>0</scPercent>
			 * <sensitive>false</sensitive>
			 * <serviceConnected>true</serviceConnected>
			 *
			 * using StringEscapeUtils.escapeEcmaScript because current apache in eclipse does not have StringEscapeUtils.escapeJavaScript
			 * StringEscapeUtils.escapeEcmaScript is the same as StringEscapeUtils.escapeJava except it encodes single quotes ' to \'
			 *
			 */

			// printElementTree(valueSet.getAllElementValues());

			logger.trace("Processing SEMANTICROLLUP " + computedInSE.getName());

			for (SemanticElementRelationship relationship : computedInSE.getRelationships()) {

				logger.trace(
					"Processing SEMANTICROLLUP Relationship " + relationship.getRelatedSemanticElement().getName());
				rulesBySemanticElement.put(relationship.getRelatedSemanticElement(), relationship.getRule());

				// if (logger.isTraceEnabled()) {
				// if (elementValueSet.getElementValuesByType(relationship.getRelatedSemanticElement()).isEmpty()) {
				//
				// logger.trace(
				// "Processing SEMANTICROLLUP Relationship No value found for " +
				// relationship.getRelatedSemanticElement().getName());
				//
				// }
				// }

				IElementValue child = findChildBySemanticElement(
					parentElement, relationship.getRelatedSemanticElement());
				if (child != null) {
					if (!valuesByParent.containsKey(parentElement)) {
						valuesByParent.put(parentElement, new ArrayList<>());
					}

					valuesByParent.get(parentElement).add(child);
				} else {
					//
					logger.trace(
						"Processing SEMANTICROLLUP Relationship No value found for " +
								relationship.getRelatedSemanticElement().getName());
				}

				// ArrayList<IElementValue> values = new ArrayList<>();

				// for (IElementValue foo2 : parentElement.getChildren()) {
				// if (foo2.getSemanticElement().getName().equals(
				// relationship.getRelatedSemanticElement().getName())) {
				// values.add(foo2);
				// }

				// }
				// if (!values.isEmpty()) {

				// }
				// for (IElementValue iev2f : elementValueSet.getElementValuesByType(
				// relationship.getRelatedSemanticElement())) {

				// logger.trace("Walk the elements " + iev2.getName());
				// IElementValue theParentForRollup = parentElement;

				// logger.trace("theParentForRollup " + theParentForRollup);
				/*
				 * Loop for the IElementValue parent - this allows for roll ups where the content is not at the same level
				 */
				// while ((theParentForRollup != null) && (theParentForRollup.getSemanticElement() != null) &&
				// !theParentForRollup.getSemanticElement().getName().equals(computedInSE.getParent().getName())) {
				// theParentForRollup = theParentForRollup.getParent();
				// }

				// if (theParentForRollup != null) {

				// } else {
				//
				// logger.error("Invalid Semantic Rollup Relationship, no apparent parent " + computedInSE.getName());
				// }

			}
			// }
			// }

			logger.trace("Root level parent = null" + valuesByParent.isEmpty());
			if (valuesByParent.isEmpty()) {
				if (computedInSE.getParent() == null) {
					logger.trace("Root level parent = null");
				} else {
					logger.trace("Root level parent" + computedInSE.getParent());
				}
			}

			/**
			 * @TODO Need to properly define roll up functionality and relationships
			 *
			 *       SCRIPT BASED - Use java script to set values leveraging LOCALSEMANTICVALUE
			 *
			 *       FUNCTION BASED - Use a java function - was added for performance - could be moot if we can compile computed scripts
			 *
			 *       COMPLEX TYPE BASED - Uses field to field
			 *
			 *       CONTAINER BASED - sets the parent container - no manipulation of value
			 *
			 *
			 *
			 */
			for (IElementValue parentValue : valuesByParent.keySet()) {
				XElementValue computedInElement = new XElementValue(computedInSE, elementValueSet);
				parentValue.addChild(computedInElement);
				computedInElement.setParent(parentValue);
				for (IElementValue rollupValue : valuesByParent.get(parentValue)) {
					// if (rollupValue.getSemanticElement().getBusinessRules() != null &&
					// !rollupValue.getSemanticElement().getBusinessRules().isEmpty()) {
					// System.err.println(rollupValue.getSemanticElement().getBusinessRules().get(0));
					// SemanticElementBusinessRule x = rollupValue.getSemanticElement().getBusinessRules().get(0);
					// String fromto = x.getRule();
					//
					// XValue foo = (XValue) rollupValue.getXValue();
					// computedInElement.getXValue().addValue(
					// (fromto.length > 1
					// ? fromto[1]
					// : fromto[0]),
					// foo.getValueByName(fromto[0]));
					// }
					Object theValue = rollupValue.getXValue().getValue();
					if (theValue != null) {

						if (theValue instanceof String) {
							String rollupRule = rulesBySemanticElement.get(rollupValue.getSemanticElement());
							// if (!StringUtils.isEmpty(rollupRule)) {
							// logger.trace("Setting value to rollup " + (String) rollupValue.getXValue().getValue());
							// if (rollupRule.startsWith("SEMANTICROLLUPFUNCTION:")) {
							// switch (parseFunctionName(rollupRule)) {
							// case "setDocumentHomeId":
							// setDocumentHomeId(
							// computedInElement, StringEscapeUtils.escapeEcmaScript(
							// (String) rollupValue.getXValue().getValue()));
							// break;
							// case "setRepositoryId":
							// setRepositoryId(
							// computedInElement, StringEscapeUtils.escapeEcmaScript(
							// (String) rollupValue.getXValue().getValue()));
							// break;
							// case "setDocumentId":
							// setDocumentId(
							// computedInElement, StringEscapeUtils.escapeEcmaScript(
							// (String) rollupValue.getXValue().getValue()));
							// break;
							//
							// case "setDocumentCode":
							// setDocumentCode(
							// computedInElement, StringEscapeUtils.escapeEcmaScript(
							// (String) rollupValue.getXValue().getValue()));
							// break;
							//
							// }

							// } else {

							getSemanticInterpreter().execute(
								SemanticInterpreter.getFunctionName(rollupValue.getSemanticElement(), computedInSE),
								computedInElement, theValue);

						} else if (theValue instanceof XDataStruct) {

							XDataStruct xds = (XDataStruct) theValue;
							getSemanticInterpreter().execute(
								SemanticInterpreter.getFunctionName(rollupValue.getSemanticElement(), computedInSE),
								computedInElement, xds);
						} else {
							String rollupRule = rulesBySemanticElement.get(rollupValue.getSemanticElement());
							if (!StringUtils.isEmpty(rollupRule)) {
								/**
								 * The rule currently is a format of fromfield,tofield or field
								 */
								String[] fromto = rollupRule.split(",");
								XValue foo = (XValue) rollupValue.getXValue();
								computedInElement.getXValue().addValue(
									(fromto.length > 1
											? fromto[1]
											: fromto[0]),
									foo.getValueByName(fromto[0]));
							} else {
								logger.trace("Container Rollup");
								rollupValue.setParent(computedInElement);
								logger.trace("Container Rollup" + rollupValue.getSemanticElement().getName());

							}
						}
					}
				}
			}

		} else

		{

			if (rule.startsWith("UPDATEVALUE:")) {
				if (elementValueSet.hasElementValuesByName(computedInSE)) {
					for (

					IElementValue value : elementValueSet.getElementValuesByName(computedInSE)) {
						getSemanticInterpreter().update(computedInSE.getName() + "_UPDATEVALUE", value);
					}
				}
			} else {
				if (computedInSE.getParent() != null) {

					XElementValue computedInElement = new XElementValue(computedInSE, elementValueSet);
					computedInElement.setParent(parentElement);
					parentElement.addChild(computedInElement);

					getSemanticInterpreter().update(computedInSE.getName() + "_COMPUTED", computedInElement);
				}

			}
		}

	}

	private void setDocumentCode(XElementValue computedInElement, String escapeEcmaScript) {
		if (computedInElement.getXValue().getValue() == null) {
			computedInElement.setValue("homeID_##_repositoryUniqueID_##_documentID_##_documentCode");
		}
		String str = (String) computedInElement.getXValue().getValue();
		str = str.replace("documentCode", escapeEcmaScript);
		computedInElement.getXValue().setValue(str);

	}

	/**
	 * @param computedInElement
	 * @param escapeEcmaScript
	 */
	private void setDocumentHomeId(XElementValue computedInElement, String escapeEcmaScript) {
		if (computedInElement.getXValue().getValue() == null) {
			computedInElement.setValue("homeID_##_repositoryUniqueID_##_documentID_##_documentCode");
		}
		String str = (String) computedInElement.getXValue().getValue();
		str = str.replace("homeID", escapeEcmaScript);
		computedInElement.getXValue().setValue(str);
	}

	/**
	 * @param computedInElement
	 * @param escapeEcmaScript
	 */
	private void setDocumentId(XElementValue computedInElement, String escapeEcmaScript) {
		if (computedInElement.getXValue().getValue() == null) {
			computedInElement.setValue("homeID_##_repositoryUniqueID_##_documentID_##_documentCode");
		}
		String str = (String) computedInElement.getXValue().getValue();
		str = str.replace("documentID", escapeEcmaScript);
		computedInElement.getXValue().setValue(str);

	}

	private List<XElementValue> setInitialValues(MessageModel mdl, JSONObject initialValues) {

		List<XElementValue> initalElements = new ArrayList<>();

		try {
			for (Object key : initialValues.keySet()) {
				for (SemanticElement x : mdl.getElementSet().getSemanticElements()) {
					if (key.equals(x.getName())) {
						walkTheValues(mdl, null, initialValues, initalElements);
					}
				}
			}

		} catch (Exception e) {
			logger.error("setInitialValues", e);
		}

		return initalElements;

	}

	private void setLeafValue(YLeaf yleaf, Object value) {
		if (value == null) {
			return;
		}
		Node node = yleaf.getNode();
		MDMIDatatype dt = getDatatype(node);
		if (!(dt.isSimple() || dt.isExternal())) {
		}
		try {
			String format = yleaf.getLeaf().getFormat();
			yleaf.setValue((String) value);
		} catch (Throwable throwable) {
		}
	}

	/**
	 * @deprecated Not sure what this was doing but overhead now
	 * @param xe
	 */
	@Deprecated
	private void setRelations(XElementValue xe) {
	}

	/**
	 * @param computedInElement
	 * @param escapeEcmaScript
	 */
	private void setRepositoryId(XElementValue computedInElement, String escapeEcmaScript) {
		if (computedInElement.getXValue().getValue() == null) {
			computedInElement.setValue("homeID_##_repositoryUniqueID_##_documentID_##_documentCode");
		}
		String str = (String) computedInElement.getXValue().getValue();
		str = str.replace("repositoryUniqueID", escapeEcmaScript);
		computedInElement.getXValue().setValue(str);

	}

	private void setYNodeValues(YNode ynode, Object value) {
		if (value == null) {
			return;
		}
		Node node = ynode.getNode();
		if (node instanceof Bag) {
			if (!(value instanceof XDataStruct)) {
				/**
				 * @TODO
				 *       The XValue,etc do not support an array of structures - so pop the value from the value
				 */
				if (value instanceof XValue) {
					XValue xValue = (XValue) value;
					setYNodeValuesForBag((YBag) ynode, xValue.getXDataStruct());
				} else {
					logger.error(
						"Invalid map: expected XDataStruct for node " + ynode.getNode().getName() + " : " +
								MdmiUtil.getNodePath(ynode.getNode()) + value.toString());
				}
			} else {
				setYNodeValuesForBag((YBag) ynode, (XDataStruct) value);
			}

		} else if (node instanceof Choice) {
			if (!(value instanceof XDataChoice)) {
				throw new IllegalArgumentException(
					"Invalid map: expected XDataChoice for node " + ynode.getNode().getName() + " : " +
							MdmiUtil.getNodePath(ynode.getNode()));
			}
			setYNodeValuesForChoice((YChoice) ynode, (XDataChoice) value);
		} else { // Leaf
			setLeafValue((YLeaf) ynode, value);
		}
	}

	private void setYNodeValuesForBag(YBag ybag, XDataStruct xds) {
		if (xds.getXValues().size() <= 0) {
			return; // nothing to set
		}
		Node node = ybag.getNode();
		Bag bag = (Bag) node;
		Collection<Node> nodes = bag.getNodes();
		for (Iterator<Node> it = nodes.iterator(); it.hasNext();) {
			Node n = it.next();

			String fieldName = n.getFieldName();
			if (fieldName == null) {
				continue;
			}
			XValue xvalue = xds.getXValue(fieldName);

			if (xvalue == null || xvalue.size() <= 0) {
				continue;
			}

			for (int i = 0; i < xvalue.size(); i++) {
				Object xv = xvalue.getValue(i);
				YNode yn = ensureYNodeExists(ybag, n, i);
				setYNodeValues(yn, xv);
			}

		}
	}

	private void setYNodeValuesForChoice(YChoice ychoice, XDataChoice xdc) {
		if (xdc.getXValue() == null) {
			return;
		}
		XValue xvalue = xdc.getXValue();
		if (xvalue != null && xvalue.size() > 0) {
			Node sel = ychoice.getChoice().getNode(xvalue.getName());
			for (int i = 0; i < xvalue.size(); i++) {
				Object xv = xvalue.getValue(i);
				YNode yn = ensureYNodeExists(ychoice, sel, i);
				setYNodeValues(yn, xv);
			}
		}
	}

	@Override
	public void updateSyntacticModel(MessageModel mdl, ElementValueSet elementValueSet, ISyntaxNode yr,
			Properties properties) {

		StopWatch watch = new StopWatch();
		watch.start();
		logger.trace("Start updateSyntacticModel ");

		if (mdl == null || elementValueSet == null || yr == null) {
			throw new IllegalArgumentException("Null argument!");
		}
		YNode yroot = (YNode) yr;

		SemanticElement rootSemantic = null;
		for (IElementValue elementValue : elementValueSet.getAllElementValues()) {
			if (elementValue.getSemanticElement() != null) {
				rootSemantic = getRoot(elementValue.getSemanticElement());
			}
			if (rootSemantic != null) {
				break;
			}
		}

		if (rootSemantic == null) {
			logger.error("NO RootElement Found ");
			return;
		}

		// HashMap<String, XElementValue> fillInTheBlanks = new HashMap<>();
		//
		// logger.trace("Root Semantic Element " + rootSemantic.getName());
		//
		// watch.split();
		// logger.trace("Set up: " + watch.toSplitString());
		//
		// for (IElementValue rootElementValue : elementValueSet.getElementValuesByName(rootSemantic)) {
		// fillInTheBlanks.put(rootSemantic.getName(), (XElementValue) rootElementValue);
		// }
		//
		// watch.split();
		// logger.trace("fillInTheBlanks: " + watch.toSplitString());
		//
		// ListIterator<IElementValue> iterator = elementValueSet.getAllElementValues().listIterator();
		//
		// while (iterator.hasNext()) {
		// IElementValue value = iterator.next();
		// if (value.getParent() == null) {
		// logger.trace("ORPHAN ELEMENT " + value.getSemanticElement().getName());
		// Stack<SemanticElement> path = new Stack<>();
		// SemanticElement currentParent = value.getSemanticElement().getParent();
		// while (currentParent != null) {
		// path.push(currentParent);
		// currentParent = currentParent.getParent();
		// }
		// IElementValue currentValueParent = null;
		// while (!path.isEmpty()) {
		// SemanticElement current = path.pop();
		// logger.trace("PATH " + current.getName());
		// if (!fillInTheBlanks.containsKey(current.getName())) {
		// XElementValue localElement = new XElementValue(current, elementValueSet, iterator);
		// if (currentValueParent != null) {
		// currentValueParent.addChild(localElement);
		// }
		// fillInTheBlanks.put(current.getName(), localElement);
		// }
		//
		// currentValueParent = fillInTheBlanks.get(current.getName());
		// }
		// if (currentValueParent != null) {
		// currentValueParent.addChild(value);
		// }
		// }
		// }

		// watch.split();
		// logger.trace("normalizeSemantics: " + watch.toSplitString());

		for (IElementValue elementValue : elementValueSet.getAllElementValues()) {
			if (elementValue.getSemanticElement() != null && elementValue.getSemanticElement().getParent() == null) {
				if (elementValue.value() instanceof XDataStruct) {
					setYNodeValuesForBag((YBag) yroot, (XDataStruct) elementValue.value());
				}
				walkModel(yroot, elementValue);
			}
		}

		watch.split();
		logger.trace("walkModel: " + watch.toSplitString());

		logger.debug("compled update syntax model");

		watch.stop();

		logger.trace("updateSyntacticModel time : " + watch.getTime());

	}

	/*
	 * (non-Javadoc)
	 *
	 * @see org.mdmi.core.ISemanticParser#updateTargetSemanticModel(org.mdmi.MessageModel, org.mdmi.core.ElementValueSet, org.mdmi.core.ISyntaxNode,
	 * java.util.Properties)
	 */
	@Override
	public void updateTargetSemanticModel(MessageModel mdl, ElementValueSet elementValueSet, ISyntaxNode yr,
			Properties properties, JSONObject targetValues) {
		StopWatch watch = new StopWatch();
		watch.start();
		logger.trace("Start updateSyntacticModel ");

		if (mdl == null || elementValueSet == null || yr == null) {
			throw new IllegalArgumentException("Null argument!");
		}

		for (IElementValue xx : elementValueSet.getAllElementValues()) {

			if (xx.getSemanticElement().getParent() != null) {

			}
			// System.err.println(xx.getSemanticElement().getUniqueId());
		}

		SemanticElement rootSemantic = null;
		for (IElementValue elementValue : elementValueSet.getAllElementValues()) {
			if (elementValue.getSemanticElement() != null) {
				rootSemantic = getRoot(elementValue.getSemanticElement());
			}
			if (rootSemantic != null) {
				break;
			}
		}

		if (rootSemantic == null) {
			logger.error("NO RootElement Found ");
			return;
		}

		HashMap<String, XElementValue> fillInTheBlanks = new HashMap<>();

		logger.trace("Root Semantic Element " + rootSemantic.getName());

		watch.split();
		logger.trace(
			"Split processOutboundTargetMessage updateTargetSemanticModel updateTargetSemanticModel one : " +
					watch.toSplitString());

		for (IElementValue rootElementValue : elementValueSet.getElementValuesByName(rootSemantic)) {
			fillInTheBlanks.put(rootSemantic.getName(), (XElementValue) rootElementValue);
		}

		watch.split();
		logger.trace(
			"Split processOutboundTargetMessage updateTargetSemanticModel updateTargetSemanticModel fillInTheBlanks : " +
					watch.toSplitString());

		ListIterator<IElementValue> iterator = elementValueSet.getAllElementValues().listIterator();

		while (iterator.hasNext()) {
			IElementValue value = iterator.next();
			if (value.getParent() == null) {
				logger.trace("ORPHAN ELEMENT " + value.getSemanticElement().getName());
				Stack<SemanticElement> path = new Stack<>();
				SemanticElement currentParent = value.getSemanticElement().getParent();
				while (currentParent != null) {
					path.push(currentParent);
					currentParent = currentParent.getParent();
				}
				IElementValue currentValueParent = null;
				while (!path.isEmpty()) {
					SemanticElement current = path.pop();
					logger.trace("PATH " + current.getName());
					if (!fillInTheBlanks.containsKey(current.getName())) {
						XElementValue localElement = new XElementValue(current, elementValueSet, iterator);
						if (currentValueParent != null) {
							currentValueParent.addChild(localElement);
						}
						fillInTheBlanks.put(current.getName(), localElement);
					}

					currentValueParent = fillInTheBlanks.get(current.getName());
				}
				if (currentValueParent != null) {
					currentValueParent.addChild(value);
				}
			}
		}

		// Reference rules can clone the same source resource into several
		// locations, which produces identical duplicate containers. Remove
		// the exact duplicates so each is serialized only once.
		for (IElementValue rootElementValue : elementValueSet.getElementValuesByName(rootSemantic)) {
			removeDuplicateSiblings(elementValueSet, rootElementValue);
		}

		watch.split();

		logger.trace(
			"Split processOutboundTargetMessage updateTargetSemanticModel updateTargetSemanticModel update all semantic containment : " +
					watch.toSplitString());

		HashMap<String, IElementValue> containers = new HashMap<>();

		for (IElementValue rootElementValue : elementValueSet.getElementValuesByName(rootSemantic)) {
			containers.put(rootElementValue.getSemanticElement().getName(), rootElementValue);
		}

		watch.split();
		logger.trace("update all semantic containment: " + watch.toSplitString());
		normalizeSemantics(mdl, elementValueSet, properties, containers);

		walkComputedIn(mdl, elementValueSet, properties, targetValues, containers);
		watch.split();
		logger.trace(
			"Split processOutboundTargetMessage updateTargetSemanticModel updateTargetSemanticModel walkComputedIn : " +
					watch.toSplitString());

		walkNullFlavor(elementValueSet, properties);

		watch.split();
		logger.trace(
			"Split processOutboundTargetMessage updateTargetSemanticModel updateTargetSemanticModel walkNullFlavor : " +
					watch.toSplitString());

	}

	/**
	 * Recursively removes exact duplicate siblings from the element value tree
	 * rooted at the given element.
	 */
	private static void removeDuplicateSiblings(ElementValueSet elementValueSet, IElementValue parent) {
		List<IElementValue> children = parent.getChildren();
		for (int i = children.size() - 1; i > 0; i--) {
			IElementValue candidate = children.get(i);
			for (int j = 0; j < i; j++) {
				if (elementValuesEqual(children.get(j), candidate)) {
					logger.trace(
						"Removing duplicate element " + candidate.getSemanticElement().getName() + " under " +
								parent.getSemanticElement().getName());
					removeElementTree(elementValueSet, candidate);
					break;
				}
			}
		}
		for (IElementValue child : parent.getChildren()) {
			removeDuplicateSiblings(elementValueSet, child);
		}
	}

	/**
	 * Removes an element value and its entire subtree from the element value
	 * set and from its parent's children.
	 */
	private static void removeElementTree(ElementValueSet elementValueSet, IElementValue value) {
		for (IElementValue child : value.getChildren()) {
			removeElementTree(elementValueSet, child);
		}
		if (value.getParent() != null) {
			value.getParent().removeChild(value);
		}
		elementValueSet.removeElementValue(value);
	}

	/**
	 * Returns true if two element values have the same semantic element, the
	 * same value, and pairwise equal children regardless of order.
	 */
	private static boolean elementValuesEqual(IElementValue a, IElementValue b) {
		if (a.getSemanticElement() == null || b.getSemanticElement() == null) {
			return false;
		}
		if (!a.getSemanticElement().getUniqueId().equals(b.getSemanticElement().getUniqueId())) {
			return false;
		}
		if (!valuesEqual(a.getXValue(), b.getXValue())) {
			return false;
		}
		List<IElementValue> aChildren = a.getChildren();
		List<IElementValue> bChildren = b.getChildren();
		if (aChildren.size() != bChildren.size()) {
			return false;
		}
		List<IElementValue> remaining = new ArrayList<>(bChildren);
		for (IElementValue aChild : aChildren) {
			IElementValue match = null;
			for (IElementValue bChild : remaining) {
				if (elementValuesEqual(aChild, bChild)) {
					match = bChild;
					break;
				}
			}
			if (match == null) {
				return false;
			}
			remaining.remove(match);
		}
		return remaining.isEmpty();
	}

	/**
	 * Returns true if two values contain equal raw values in the same order.
	 */
	private static boolean valuesEqual(IValue a, IValue b) {
		if (a == null || b == null) {
			return a == b;
		}
		List<Object> aValues = a.getValues();
		List<Object> bValues = b.getValues();
		if (aValues.size() != bValues.size()) {
			return false;
		}
		for (int i = 0; i < aValues.size(); i++) {
			if (!rawValuesEqual(aValues.get(i), bValues.get(i))) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Compares raw value objects; structured and choice values are compared by
	 * content, simple values by their string form.
	 */
	private static boolean rawValuesEqual(Object a, Object b) {
		if (a == null || b == null) {
			return a == b;
		}
		if (a instanceof XDataStruct && b instanceof XDataStruct) {
			return dataStructsEqual((XDataStruct) a, (XDataStruct) b);
		}
		if (a instanceof XDataChoice && b instanceof XDataChoice) {
			return dataChoicesEqual((XDataChoice) a, (XDataChoice) b);
		}
		return a.toString().equals(b.toString());
	}

	private static boolean dataStructsEqual(XDataStruct a, XDataStruct b) {
		if (!a.getFields().equals(b.getFields())) {
			return false;
		}
		for (String fieldName : a.getFields()) {
			if (!valuesEqual(a.getXValue(fieldName), b.getXValue(fieldName))) {
				return false;
			}
		}
		return true;
	}

	private static boolean dataChoicesEqual(XDataChoice a, XDataChoice b) {
		if (!java.util.Objects.equals(a.getChoiceName(), b.getChoiceName())) {
			return false;
		}
		return valuesEqual(a.getXValue(), b.getXValue());
	}

	void normalizeSemantics(MessageModel mdl, ElementValueSet elementValueSet, Properties properties,
			HashMap<String, IElementValue> containers) {

		ListIterator<IElementValue> iterator = elementValueSet.getAllElementValues().listIterator();

		while (iterator.hasNext()) {
			IElementValue elementValue = iterator.next();
			if (elementValue.getSemanticElement() != null) {

				normalizeSemanticContainers(elementValueSet, elementValue, iterator);
			}
		}

	}

	void collectComputedIn(List<SemanticElement> foundElements, SemanticElement se) {
		for (SemanticElement sec : se.getChildren()) {
			if (sec.isComputedIn()) {
				foundElements.add(sec);
			}
		}

	}

	void walkElements(List<ComputedIn> computedElements, IElementValue element, int count) {

		for (IElementValue child : element.getChildren()) {
			walkElements(computedElements, child, count + 5);
		}

		ComputedIn computedIn = new ComputedIn();
		computedIn.elementValue = element;
		collectComputedIn(computedIn.foundElements, element.getSemanticElement());

		computedElements.add(computedIn);

	}

	public static class ComputedIn {
		public IElementValue elementValue;

		public List<SemanticElement> foundElements = new ArrayList<>();
	}

	void walkComputedIn(MessageModel mdl, ElementValueSet elementValueSet, Properties properties,
			JSONObject targetValues, HashMap<String, IElementValue> containers) {

		StopWatch watch = new StopWatch();
		watch.start();

		List<ComputedIn> computedElements = new ArrayList<>();

		ArrayList<SemanticElement> rootComputedElements = new ArrayList<>();

		List<IElementValue> foundElements = new ArrayList<>();

		for (IElementValue ses : elementValueSet.getAllElementValues()) {

			if (ses.getParent() == null) {
				walkElements(computedElements, ses, 1);
			}

		}

		watch.split();
		logger.trace(
			"Split processOutboundTargetMessage updateTargetSemanticModel updateTargetSemanticModel walkComputedIn computedElementsContainers : " +
					watch.toSplitString());

		for (ComputedIn computedIn : computedElements) {

			for (SemanticElement se : computedIn.foundElements) {

				EList<String> seProperties = se.getPropertyQualifier();

				boolean shouldRun = true;
				if (!seProperties.isEmpty()) {
					for (String seProperty : seProperties) {

						String[] notsure = seProperty.split(":");

						if (!StringUtils.isEmpty(seProperty) && targetValues != null &&
								!targetValues.containsKey(
									(notsure.length == 2
											? notsure[1]
											: notsure[0]))) {
							shouldRun = false;
						}
					}
				}
				if (!shouldRun) {
					continue;
				}

				logger.trace("Process computedin " + se.getName());
				String rule = se.getComputedInValue().getExpression();
				String lang = se.getComputedInValue().getLanguage();
				XElementValue computedInElement = new XElementValue(se, elementValueSet);

				computedIn.elementValue.addChild(computedInElement);
				computedInElement.setParent(computedIn.elementValue);

				if ("Value".equals(lang)) {
					logger.trace("Process computedin value " + rule);
					computedInElement.getXValue().setValue(rule);
				} else {
					logger.trace("Process computedin rule " + rule);
					computedInElement.getParent().getUniqueId();
					this.getSemanticInterpreter().execute(
						se.getName() + "_COMPUTEDIN", computedInElement, targetValues);
				}

			}

		}

		for (IElementValue elementValue : foundElements) {

			if (elementValue.getSemanticElement() != null) {

				for (SemanticElement child : elementValue.getSemanticElement().getChildren()) {

					if (child.isComputedIn()) {

						boolean ran = false;
						for (IElementValue ce : elementValue.getChildren()) {
							if (ce.getSemanticElement().getName().equals(child.getName())) {
								ran = true;
							}
						}

						if (ran) {
							continue;
						}

						EList<String> foo = child.getPropertyQualifier();
						boolean shouldRun = true;
						if (!foo.isEmpty()) {
							for (String bar : foo) {
								if (!StringUtils.isEmpty(bar) && !targetValues.containsKey(bar)) {
									shouldRun = false;
								}
							}
						}

						if (!shouldRun) {
							continue;
						}

						logger.trace("Process computedin " + child.getName());
						String rule = child.getComputedInValue().getExpression();
						String lang = child.getComputedInValue().getLanguage();
						XElementValue computedInElement = new XElementValue(child, elementValueSet);
						elementValue.addChild(computedInElement);
						if ("Value".equals(lang)) {
							logger.trace("Process computedin value " + rule);
							computedInElement.getXValue().setValue(rule);
						} else {
							logger.trace("Process computedin rule " + rule);
							computedInElement.getParent().getUniqueId();
							this.getSemanticInterpreter().execute(
								child.getName() + "_COMPUTEDIN", computedInElement, targetValues);
						}

					}

				}
			}

		}

		watch.split();
		logger.trace(
			"Split processOutboundTargetMessage updateTargetSemanticModel updateTargetSemanticModel walkComputedIn computedElementsContainers  process : " +
					watch.toSplitString());

		for (SemanticElement child : rootComputedElements) {
			logger.trace("Walk for computedin " + child.getName());
			if (child.isComputedIn()) {
				String rule = child.getComputedInValue().getExpression();
				String lang = child.getComputedInValue().getLanguage();
				XElementValue computedInElement = new XElementValue(child, elementValueSet);

				if ("Value".equals(lang)) {
					computedInElement.getXValue().setValue(rule);
				} else {
					logger.trace("Process computedin " + child.getName());
					logger.trace("Process computedin rule " + rule);

					logger.trace("Process computedin rule " + rule);

					this.getSemanticInterpreter().execute(
						child.getName() + "_COMPUTEDIN", computedInElement, targetValues);

				}

				for (IElementValue parentValue : elementValueSet.getElementValuesByName(child.getParent())) {
					parentValue.addChild(computedInElement);
					break;
				}
			}

		}

		watch.split();
		logger.trace(
			"Split processOutboundTargetMessage updateTargetSemanticModel updateTargetSemanticModel walkComputedIn rootComputedElements  process : " +
					watch.toSplitString());

	}

	/**
	 * walkModel is a recursive method used to populate the YBag
	 *
	 * @param currentYBag
	 * @param elementValue
	 */

	void walkModel(YNode currentYBag, IElementValue elementValue) {

		logger.trace("walkModel : " + elementValue.getName());

		HashMap<Node, YNode> createdNodes = new HashMap<>();

		for (IElementValue childElementValue : elementValue.getChildren()) {
			Stack<Node> bags = new Stack<>();

			getPath(bags, currentYBag.getNode(), childElementValue.getSemanticElement().getSyntaxNode());

			logger.trace("walkModel child : " + childElementValue.getName());

			YNode ynode = currentYBag;
			while (!bags.isEmpty()) {
				Node newNode = bags.pop();

				YNode child = null;
				if (newNode instanceof Choice) {
					if (!createdNodes.containsKey(newNode)) {
						logger.trace("Create YChoice: " + newNode.getName());
						createdNodes.put(newNode, new YChoice((Choice) newNode, ynode));
						child = createdNodes.get(newNode);
						ynode.addYNode(child);
					}
					child = createdNodes.get(newNode);
				}
				if (newNode instanceof Bag) {

					if (newNode.getMaxOccurs() != 1 || !createdNodes.containsKey(newNode)) {

						logger.trace("Create YBag: " + newNode.getName());
						createdNodes.put(newNode, new YBag((Bag) newNode, ynode));

						child = createdNodes.get(newNode);
						if (childElementValue.value() != null) {
							if (childElementValue.value() instanceof XDataStruct) {
								setYNodeValuesForBag((YBag) child, (XDataStruct) childElementValue.value());
							} else {

								logger.error(
									" Syntax Model Populating Error/Mismatch - Possible missing proper semantic containment/container " +
											elementValue.getSemanticElement().getName() + " " +
											getFullPathForNode(child.getNode()) + " " + childElementValue.value());

							}
						}
						ynode.addYNode(child);
					}
					child = createdNodes.get(newNode);

				}
				if (newNode instanceof LeafSyntaxTranslator) {
					if (!createdNodes.containsKey(newNode)) {

						logger.trace("Create YLeaf: " + newNode.getName());

						createdNodes.put(newNode, new YLeaf((LeafSyntaxTranslator) newNode, ynode));
						child = createdNodes.get(newNode);
						setLeafValue((YLeaf) child, childElementValue.value());
						ynode.addYNode(child);
					}
					child = createdNodes.get(newNode);

				}

				ynode = child;
			}

			if (ynode != null) {

				logger.trace("ynode setvalue " + ynode.getNode().getName() + " : " + childElementValue.getXValue());
				ynode.setElementValue(childElementValue);
				walkModel(ynode, childElementValue);
			}
		}

	}

	void walkNullFlavor(ElementValueSet elementValueSet, Properties properties) {

		ArrayList<Pair<IElementValue, SemanticElement>> toRun = new ArrayList<>();

		for (IElementValue elementValue : elementValueSet.getAllElementValues()) {

			logger.trace("walkNullFlavor " + elementValue.getSemanticElement().getName());

			if (elementValue.getSemanticElement() != null) {
				for (SemanticElement child : elementValue.getSemanticElement().getChildren()) {

					if (child.isNullFlavor()) {

						boolean runForElement = true;

						for (SemanticElementRelationship ser : child.getRelationships()) {
							for (IElementValue childElement : elementValue.getChildren()) {
								if (ser.getRelatedSemanticElement() != null) {
									if (childElement.getSemanticElement().getName().equals(
										ser.getRelatedSemanticElement().getName())) {

										logger.trace(
											"do not run found element " + childElement.getSemanticElement().getName());
										runForElement = false;
									}
									if (ser.getRelatedSemanticElement().isComputedIn()) {

										logger.trace(
											"do not run, isComputedIn" + childElement.getSemanticElement().getName());

										runForElement = false;
									}
								} else {
									logger.error(
										"Error! processing Null Flavor " + child.getName() +
												", NULLFLAVOR relationship missing semantic element");
									runForElement = false;
								}
							}

						}

						if (runForElement) {
							toRun.add(Pair.of(elementValue, child));
						}
					}
				}
			}
		}

		for (Pair<IElementValue, SemanticElement> nullFlavorToRun : toRun) {
			try {
				SemanticElementRelationship ser = nullFlavorToRun.getRight().getRelationshipByName("NULLFLAVOR");
				logger.trace("Running Null Flavor " + ser.getRelatedSemanticElement().getName());
				XElementValue nullFlavor = new XElementValue(ser.getRelatedSemanticElement(), elementValueSet);
				this.getSemanticInterpreter().execute(
					"setNullFlavorFor" + nullFlavorToRun.getRight().getName(), nullFlavor, properties);
				nullFlavorToRun.getLeft().addChild(nullFlavor);
				nullFlavor.setParent(nullFlavorToRun.getLeft());

			} catch (Exception e) {
				logger.error("Error processing null flavor " + nullFlavorToRun.getRight().getName(), e);
			}
		}
	}

	private void walkTheValues(MessageModel mdl, XElementValue parent, JSONObject theValues,
			List<XElementValue> initalElements) {
		for (Object key : theValues.keySet()) {

			for (SemanticElement x : mdl.getElementSet().getSemanticElements()) {
				if (key.equals(x.getName())) {
					XElementValue element = new XElementValue(x, valueSet);

					if (parent != null) {
						parent.addChild(element);
					} else {
						initalElements.add(element);
					}

					if (x.getDatatype() != null && "Container".endsWith(x.getDatatype().getName())) {
						parent = element;
						walkTheValues(mdl, parent, (JSONObject) theValues.get(key), initalElements);
					} else {

						Object vv = theValues.get(key);
						if (vv instanceof JSONObject) {
							JSONObject ddd = (JSONObject) theValues.get(key);

							XDataStruct xs = new XDataStruct(parent.getXValue(), true);

							for (Object vkey : ddd.keySet()) {
								xs.setValueSafely((String) vkey, theValues.get(vkey));
							}
							element.getXValue().addValue(xs);
						} else {
							element.getXValue().addValue(vv);

						}
					}

				}
			}
		}

	}
}
