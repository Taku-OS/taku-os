/**
 * The few DOM operations react-dom needs to mount and update a tree, so a test can run real
 * components with real hooks and memoization outside a browser. Nothing is laid out or painted.
 * Install it before the first import of `react-dom/client`.
 */
class HeadlessNode {
  parentNode = null;
  childNodes = [];
  style = {setProperty() {}};
  constructor(ownerDocument, nodeType, nodeName) { Object.assign(this, {ownerDocument, nodeType, nodeName, tagName: nodeName}); }
  get firstChild() { return this.childNodes[0] ?? null; }
  get lastChild() { return this.childNodes.at(-1) ?? null; }
  get nextSibling() { return this.parentNode?.childNodes[this.parentNode.childNodes.indexOf(this) + 1] ?? null; }
  set textContent(text) { this.childNodes = text ? [this.ownerDocument.createTextNode(text)] : []; }
  appendChild(child) { return this.insertBefore(child, null); }
  insertBefore(child, before) {
    child.parentNode?.removeChild(child);
    const at = before ? this.childNodes.indexOf(before) : this.childNodes.length;
    this.childNodes.splice(at, 0, child);
    child.parentNode = this;
    return child;
  }
  removeChild(child) {
    this.childNodes = this.childNodes.filter(node => node !== child);
    child.parentNode = null;
    return child;
  }
  setAttribute() {}
  removeAttribute() {}
  addEventListener() {}
  removeEventListener() {}
}

export function installHeadlessDocument() {
  const document = new HeadlessNode(null, 9, '#document');
  document.ownerDocument = document;
  document.createElement = name => Object.assign(new HeadlessNode(document, 1, name.toUpperCase()), {namespaceURI: 'http://www.w3.org/1999/xhtml'});
  document.createTextNode = text => Object.assign(new HeadlessNode(document, 3, '#text'), {nodeValue: text});
  document.documentElement = document.appendChild(document.createElement('html'));
  document.body = document.documentElement.appendChild(document.createElement('body'));
  document.activeElement = document.body;
  document.defaultView = globalThis;
  Object.assign(globalThis, {window: globalThis, document, HTMLIFrameElement: class {}, IS_REACT_ACT_ENVIRONMENT: true});
  return document;
}
